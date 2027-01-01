package io.github.audiz.wave

import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.TrackPlayStatsStore
import kotlin.concurrent.Volatile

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
