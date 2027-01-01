package io.github.audiz.likes

import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.YandexLikedAlbum
import io.github.audiz.models.YandexLikedArtist
import kotlinx.serialization.Serializable

@Serializable
data class LikedArtistRef(
    val id: Long = 0L,
    val name: String = "",
)

@Serializable
data class LikedArtistEntry(
    val id: Long = 0L,
    val name: String = "",
    val genres: List<String> = emptyList(),
    val available: Boolean = true,
    val likedAtMs: Long = 0L,
)

@Serializable
data class LikedAlbumEntry(
    val id: Long = 0L,
    val title: String = "",
    val artists: List<LikedArtistRef> = emptyList(),
    val genre: String? = null,
    val year: Int? = null,
    val trackCount: Int = 0,
    val likedAtMs: Long = 0L,
    val isCompilation: Boolean = false,
)

@Serializable
data class DislikedArtistEntry(
    val id: Long = 0L,
    val name: String = "",
)

@Serializable
data class YandexHistoryTrackEntry(
    val trackId: String = "",
    val title: String = "",
    val artist: String = "",
    val artists: List<LikedArtistRef> = emptyList(),
    val genre: String? = null,
    val year: Int? = null,
    val durationMs: Long = 0L,
    val coverUri: String? = null,
)

@Serializable
data class UserCollectionSnapshot(
    val version: Int = 1,
    val syncedAtMs: Long = 0L,
    val likedArtists: List<LikedArtistEntry> = emptyList(),
    val likedAlbums: List<LikedAlbumEntry> = emptyList(),
    val dislikedArtists: List<DislikedArtistEntry> = emptyList(),
    val recentHistoryTracks: List<YandexHistoryTrackEntry> = emptyList(),
)

internal data class CollectionArtistSignal(
    val normKey: String,
    val displayName: String,
    val yandexArtistId: Long = 0L,
    val weight: Float,
    val isExplicitlyLiked: Boolean,
    val likedAtMs: Long = 0L,
    val genres: List<String> = emptyList(),
    val representativeYear: Int? = null,
    val sourceMask: Int = 0,
)

internal data class UserCollectionTasteBundle(
    val artistSignals: List<CollectionArtistSignal> = emptyList(),
    val artistSignalByNorm: Map<String, CollectionArtistSignal> = emptyMap(),
    val protectedArtistKeys: Set<String> = emptySet(),
    val yandexArtistIdByNorm: Map<String, Long> = emptyMap(),
    val genreWeights: Map<String, Float> = emptyMap(),
    val fallbackSeedTracks: List<FullTrackInfo> = emptyList(),
    val dislikedArtistNames: Set<String> = emptySet(),
) {
    val isEmpty: Boolean
        get() = artistSignals.isEmpty() && fallbackSeedTracks.isEmpty() && dislikedArtistNames.isEmpty()

    companion object {
        val EMPTY = UserCollectionTasteBundle()
    }
}

internal fun YandexLikedArtist.toEntry(): LikedArtistEntry = LikedArtistEntry(
    id = id,
    name = name.trim(),
    genres = genres,
    available = available,
    likedAtMs = likedAtMs,
)

internal fun LikedArtistEntry.toFullArtistInfo(): FullArtistInfo = FullArtistInfo(
    id = id,
    name = name,
    available = available,
)

internal fun YandexLikedAlbum.toEntry(): LikedAlbumEntry = LikedAlbumEntry(
    id = id,
    title = title.trim(),
    artists = artists.mapNotNull { a ->
        val clean = a.name.trim()
        if (clean.isEmpty()) null else LikedArtistRef(id = a.id, name = clean)
    },
    genre = genre,
    year = year,
    trackCount = trackCount,
    likedAtMs = likedAtMs,
    isCompilation = isCompilation,
)

internal fun FullTrackInfo.toYandexHistoryTrackEntry(): YandexHistoryTrackEntry? {
    val cleanId = id.trim()
    val cleanTitle = title.trim()
    val refs = artists.mapNotNull { a ->
        val clean = a.name.trim()
        if (clean.isEmpty()) null else LikedArtistRef(id = a.id, name = clean)
    }
    if (cleanId.isEmpty() || cleanTitle.isEmpty() || refs.isEmpty()) return null
    val album = albums.firstOrNull()
    return YandexHistoryTrackEntry(
        trackId = cleanId,
        title = cleanTitle,
        artist = refs.joinToString(", ") { it.name },
        artists = refs,
        genre = album?.genre?.trim()?.takeIf { it.isNotEmpty() },
        year = album?.year?.takeIf { it in 1900..2100 },
        durationMs = durationMs.coerceAtLeast(0L),
        coverUri = coverUri?.trim()?.takeIf { it.isNotEmpty() },
    )
}

internal fun YandexHistoryTrackEntry.toFullTrackInfo(): FullTrackInfo {
    val resolvedArtists = if (artists.isNotEmpty()) {
        artists.map { FullArtistInfo(id = it.id, name = it.name, available = true) }
    } else {
        artist.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { FullArtistInfo(id = 0L, name = it, available = true) }
    }
    val resolvedAlbums = if (!genre.isNullOrBlank() || (year != null && year > 1900)) {
        listOf(FullAlbumInfo(id = 0L, title = "", year = year, genre = genre))
    } else {
        emptyList()
    }
    return FullTrackInfo(
        id = trackId,
        title = title,
        durationMs = durationMs,
        artists = resolvedArtists,
        albums = resolvedAlbums,
        coverUri = coverUri,
        available = true,
    )
}
