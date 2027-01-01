package io.github.audiz.wave

import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.TrackPlayStatsStore
import kotlin.concurrent.Volatile
import kotlin.math.min

internal class WaveTasteGraphHelper(
    private val likedTracksStore: LikedTracksStore,
    private val trackPlayStatsStore: TrackPlayStatsStore,
    private val artistSimilarityStore: ArtistSimilarityStore,
    private val getCollectionSignals: () -> UserCollectionTasteBundle = { UserCollectionTasteBundle.EMPTY },
) {
    private data class CachedArtistGenreFamilies(
        val likesMutationVersion: Long,
        val familyByArtist: Map<String, String>,
    )

    @Volatile
    private var cachedArtistGenreFamilies: CachedArtistGenreFamilies? = null

    fun collectCoreTasteArtists(): Set<String> {
        val (_, likes) = likedTracksStore.allEntriesUnorderedSnapshot()
        val softLikedArtists = trackPlayStatsStore.snapshot().softLikedPrimaryArtists(minCompletions = 2)
        val collectionSignals = getCollectionSignals()
        if (likes.isEmpty() && softLikedArtists.isEmpty() && collectionSignals.protectedArtistKeys.isEmpty()) {
            return emptySet()
        }
        val core = HashSet<String>(likes.size + softLikedArtists.size + collectionSignals.protectedArtistKeys.size)
        for (like in likes) {
            val primary = like.artist.substringBefore(",").trim()
            if (primary.isNotEmpty()) core.add(primary)
        }
        core.addAll(softLikedArtists)
        for (sig in collectionSignals.artistSignals) {
            if (sig.isExplicitlyLiked && sig.displayName.isNotBlank()) {
                core.add(sig.displayName)
            }
        }
        return core
    }

    fun reinforceWaveVibeInGraph(
        anchorTracks: List<FullTrackInfo>,
        targetTrack: FullTrackInfo,
        liked: Boolean,
    ) {
        val targetArtist = targetTrack.artists.firstOrNull()?.name?.trim().orEmpty()
        if (targetArtist.isEmpty() || anchorTracks.isEmpty()) return
        val anchorArtists = anchorTracks
            .mapNotNull { it.artists.firstOrNull()?.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
            .distinct()
        if (anchorArtists.isEmpty()) return

        val baseFamilies = resolveDominantGenreFamiliesCached()
        val familyByArtist = HashMap<String, String>(baseFamilies.size + anchorTracks.size + 1)
        familyByArtist.putAll(baseFamilies)
        for (track in anchorTracks + targetTrack) {
            val artistNorm = normalizeGraphArtist(track.artists.firstOrNull()?.name.orEmpty())
            val rawGenre = track.albums.firstOrNull()?.genre
                ?.let(::normalizeTrackTastePart)
                ?.takeIf { it.isNotEmpty() }
            if (artistNorm.isNotEmpty() && rawGenre != null && artistNorm !in familyByArtist) {
                familyByArtist[artistNorm] = waveGenreFamily(rawGenre)
            }
        }
        artistSimilarityStore.reinforcePositiveVibe(
            anchorArtists = anchorArtists,
            targetArtist = targetArtist,
            liked = liked,
            weightScaleForAnchor = if (familyByArtist.isNotEmpty()) {
                { anchorNorm, targetNorm ->
                    val anchorFamily = familyByArtist[anchorNorm]
                    val targetFamily = familyByArtist[targetNorm]
                    if (anchorFamily != null && targetFamily != null && anchorFamily != targetFamily) 0.45f else 1f
                }
            } else {
                null
            },
        )
    }

    fun recordCoListenTransition(
        prevArtist: String,
        prevGenre: String?,
        targetArtist: String,
        targetGenre: String?,
        liked: Boolean = false,
    ) {
        val prevClean = prevArtist.trim()
        val targetClean = targetArtist.trim()
        if (prevClean.isEmpty() || targetClean.isEmpty()) return
        val prevNorm = normalizeGraphArtist(prevClean)
        val targetNorm = normalizeGraphArtist(targetClean)
        if (prevNorm.isEmpty() || targetNorm.isEmpty() || prevNorm == targetNorm) return

        val baseFamilies = resolveDominantGenreFamiliesCached()
        val prevFamily = prevGenre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::waveGenreFamily)
            ?: baseFamilies[prevNorm]
        val targetFamily = targetGenre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::waveGenreFamily)
            ?: baseFamilies[targetNorm]

        artistSimilarityStore.reinforcePositiveVibe(
            anchorArtists = listOf(prevClean),
            targetArtist = targetClean,
            liked = liked,
            weightScaleForAnchor = if (prevFamily != null && targetFamily != null && prevFamily != targetFamily) {
                { _, _ -> 0.45f }
            } else {
                null
            },
        )
    }

    fun weakenCoListenTransition(prevArtist: String, skippedArtist: String) {
        if (prevArtist.isBlank() || skippedArtist.isBlank()) return
        artistSimilarityStore.weakenEdge(prevArtist, skippedArtist)
    }

    fun ingestBehavioralSources(
        playlistArtistGroups: List<Set<String>> = emptyList(),
        localPlaylistEdges: Map<String, Map<String, Float>> = emptyMap(),
        yandexHistoryTracks: List<FullTrackInfo> = emptyList(),
        localHistoryPairs: List<Pair<String, String>> = emptyList(),
    ): Int {
        if (playlistArtistGroups.isEmpty() &&
            localPlaylistEdges.isEmpty() &&
            yandexHistoryTracks.size < 2 &&
            localHistoryPairs.isEmpty()
        ) {
            return 0
        }
        val combined = HashMap<String, MutableMap<String, Float>>()
        fun addMaxEdge(rawA: String, rawB: String, weight: Float) {
            val a = normalizeGraphArtist(rawA)
            val b = normalizeGraphArtist(rawB)
            if (a.isEmpty() || b.isEmpty() || a == b || weight <= 0f) return
            val clamped = min(1f, weight)
            val na = combined.getOrPut(a) { HashMap() }
            if (clamped > (na[b] ?: 0f)) na[b] = clamped
            val nb = combined.getOrPut(b) { HashMap() }
            if (clamped > (nb[a] ?: 0f)) nb[a] = clamped
        }

        for ((rawA, neighbors) in localPlaylistEdges) {
            for ((rawB, w) in neighbors) {
                addMaxEdge(rawA, rawB, w)
            }
        }

        for (group in playlistArtistGroups) {
            val normalized = group.mapNotNullTo(LinkedHashSet(group.size)) {
                normalizeGraphArtist(it).takeIf { n -> n.isNotEmpty() }
            }
            if (normalized.size !in 2..60) continue
            val edgeWeight = (1.6f / normalized.size.toFloat()).coerceIn(0.12f, 0.45f)
            val list = normalized.toList()
            for (i in list.indices) {
                val a = list[i]
                for (j in i + 1 until list.size) {
                    addMaxEdge(a, list[j], edgeWeight)
                }
            }
        }

        val baseFamilies = resolveDominantGenreFamiliesCached()
        val familyByArtist = HashMap<String, String>(baseFamilies.size + yandexHistoryTracks.size).apply {
            putAll(baseFamilies)
        }
        for (track in yandexHistoryTracks) {
            val norm = normalizeGraphArtist(track.artists.firstOrNull()?.name.orEmpty())
            val genre = track.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }
            if (norm.isNotEmpty() && genre != null && norm !in familyByArtist) {
                familyByArtist[norm] = waveGenreFamily(genre)
            }
        }

        fun pairFamilyScale(normA: String, normB: String): Float {
            val fa = familyByArtist[normA]
            val fb = familyByArtist[normB]
            return if (fa != null && fb != null && fa != fb) 0.55f else 1f
        }

        if (yandexHistoryTracks.size >= 2) {
            val ymPairCounts = HashMap<Pair<String, String>, Int>()
            for (i in 0 until yandexHistoryTracks.lastIndex) {
                val a = normalizeGraphArtist(yandexHistoryTracks[i].artists.firstOrNull()?.name.orEmpty())
                val b = normalizeGraphArtist(yandexHistoryTracks[i + 1].artists.firstOrNull()?.name.orEmpty())
                if (a.isEmpty() || b.isEmpty() || a == b) continue
                val key = if (a < b) a to b else b to a
                ymPairCounts[key] = (ymPairCounts[key] ?: 0) + 1
            }
            for ((pair, count) in ymPairCounts) {
                val baseW = min(0.32f, 0.14f + (count - 1) * 0.08f)
                addMaxEdge(pair.first, pair.second, baseW * pairFamilyScale(pair.first, pair.second))
            }
        }

        if (localHistoryPairs.isNotEmpty()) {
            val localPairCounts = HashMap<Pair<String, String>, Int>()
            for ((rawA, rawB) in localHistoryPairs) {
                val a = normalizeGraphArtist(rawA)
                val b = normalizeGraphArtist(rawB)
                if (a.isEmpty() || b.isEmpty() || a == b) continue
                val key = if (a < b) a to b else b to a
                localPairCounts[key] = (localPairCounts[key] ?: 0) + 1
            }
            for ((pair, count) in localPairCounts) {
                val baseW = min(0.45f, 0.14f + (count - 1) * 0.10f)
                addMaxEdge(pair.first, pair.second, baseW * pairFamilyScale(pair.first, pair.second))
            }
        }

        return if (combined.isEmpty()) 0 else artistSimilarityStore.mergeEdges(combined)
    }

    private fun resolveDominantGenreFamiliesCached(): Map<String, String> {
        val currentVersion = likedTracksStore.currentMutationVersion
        val cached = cachedArtistGenreFamilies
        if (cached != null && cached.likesMutationVersion == currentVersion) {
            return cached.familyByArtist
        }
        val (snapVersion, likes) = likedTracksStore.allEntriesUnorderedSnapshot()
        val built = buildDominantGenreFamilyByArtist(likes)
        cachedArtistGenreFamilies = CachedArtistGenreFamilies(snapVersion, built)
        return built
    }
}
