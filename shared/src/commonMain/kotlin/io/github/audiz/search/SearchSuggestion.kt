package io.github.audiz.search

import io.github.audiz.models.ArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.TrackInfo
import io.github.audiz.models.TypedResult

enum class SearchSuggestionType(val label: String) {
    LOCAL_TRACK("На диске"),
    ARTIST("Артист"),
    TRACK("Трек"),
    QUERY("Запрос")
}

sealed interface SuggestionPlaylistRef {
    val title: String

    data class Local(val playlist: LocalPlaylist) : SuggestionPlaylistRef {
        override val title: String get() = playlist.title
    }

    data class Yandex(val playlist: PlaylistInfo) : SuggestionPlaylistRef {
        override val title: String get() = playlist.title
    }
}

data class SearchSuggestion(
    val title: String,
    val type: SearchSuggestionType,
    val artist: ArtistInfo? = null,
    val track: TrackInfo? = null,
    val subtitle: String? = null,
    val localTrack: FullTrackInfo? = null,
    val playlist: SuggestionPlaylistRef? = null,
)

internal class PlaylistTrackIndex(
    localPlaylists: List<LocalPlaylist>,
    userPlaylists: List<PlaylistInfo>,
    userPlaylistsTrackIds: Map<Long, Set<String>>,
) {
    private val localByPath: Map<String, LocalPlaylist>
    private val yandexByTrackId: Map<String, PlaylistInfo>

    init {
        val localMap = HashMap<String, LocalPlaylist>()
        for (playlist in localPlaylists) {
            for (rawPath in playlist.trackPaths) {
                val normalized = rawPath.replace('\\', '/')
                if (normalized !in localMap) localMap[normalized] = playlist
                val clean = normalized.removePrefix("local:")
                if (clean !in localMap) localMap[clean] = playlist
            }
        }
        localByPath = localMap

        val yandexByKind = HashMap<Long, PlaylistInfo>(userPlaylists.size)
        for (playlist in userPlaylists) {
            val kind = playlist.kind ?: continue
            yandexByKind[kind] = playlist
        }
        val yandexMap = HashMap<String, PlaylistInfo>()
        for ((kind, trackIds) in userPlaylistsTrackIds) {
            val playlist = yandexByKind[kind] ?: continue
            for (id in trackIds) {
                if (id !in yandexMap) yandexMap[id] = playlist
                val clean = id.removePrefix("local:").substringBefore(":")
                if (clean !in yandexMap) yandexMap[clean] = playlist
            }
        }
        yandexByTrackId = yandexMap
    }

    fun findForLocalTrack(track: FullTrackInfo): SuggestionPlaylistRef? {
        val realPath = track.realId?.replace('\\', '/')
        val idPath = track.id.replace('\\', '/')
        val cleanId = idPath.removePrefix("local:")
        val local = (realPath?.let { localByPath[it] ?: localByPath[it.removePrefix("local:")] })
            ?: localByPath[idPath]
            ?: localByPath[cleanId]
        if (local != null) return SuggestionPlaylistRef.Local(local)

        val cleanTrackId = (track.realId?.ifBlank { null } ?: track.id)
            .removePrefix("local:")
            .substringBefore(":")
        val rawTrackId = track.id.removePrefix("local:").substringBefore(":")
        val yandex = yandexByTrackId[cleanTrackId] ?: yandexByTrackId[rawTrackId] ?: yandexByTrackId[track.id]
        return yandex?.let { SuggestionPlaylistRef.Yandex(it) }
    }

    fun findForOnlineTrack(track: TrackInfo): SuggestionPlaylistRef? {
        val cleanId = track.id.substringBefore(":")
        val yandex = yandexByTrackId[track.id] ?: yandexByTrackId[cleanId]
        return yandex?.let { SuggestionPlaylistRef.Yandex(it) }
    }
}

internal fun formatArtistSubtitle(artist: ArtistInfo): String? {
    val genres = artist.genres.take(2).joinToString(", ")
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        .takeIf { it.isNotBlank() }
    val tracks = artist.counts?.tracks?.takeIf { it > 0 }?.let { "$it треков" }
    val likes = artist.likesCount?.takeIf { it > 0 }?.let {
        when {
            it >= 1_000_000 -> "${(it / 100_000) / 10.0}M лайков"
            it >= 1_000 -> "${it / 1_000}K лайков"
            else -> "$it лайков"
        }
    }
    return listOfNotNull(genres, tracks, likes).joinToString(" • ").takeIf { it.isNotBlank() }
}

internal fun formatTrackSubtitle(track: TrackInfo): String? {
    return track.artists.map { it.name }.filter { it.isNotBlank() }.joinToString(", ").takeIf { it.isNotBlank() }
}

internal fun buildSearchSuggestions(
    query: String,
    results: List<TypedResult>,
    localTracks: List<FullTrackInfo> = emptyList(),
    playlistIndex: PlaylistTrackIndex? = null,
): List<SearchSuggestion> {
    val text = query.trim()
    if (text.isEmpty()) return emptyList()
    val seen = mutableSetOf<String>()

    val localMatches = if (localTracks.isNotEmpty()) {
        val queryWords = text.lowercase().split(" ", "-", "_").filter { it.isNotBlank() }
        localTracks.asSequence()
            .filter { t ->
                val title = t.title.lowercase()
                val artists = t.artists.joinToString(" ") { it.name }.lowercase()
                val albums = t.albums.joinToString(" ") { it.title }.lowercase()
                val fileName = (t.realId?.substringAfterLast('/') ?: "").lowercase()

                title.contains(text, ignoreCase = true) ||
                artists.contains(text, ignoreCase = true) ||
                albums.contains(text, ignoreCase = true) ||
                fileName.contains(text, ignoreCase = true) ||
                (queryWords.size > 1 && queryWords.all { w ->
                    title.contains(w) || artists.contains(w) || fileName.contains(w) || albums.contains(w)
                })
            }
            .take(2)
            .mapNotNull { t ->
                val key = "local:${t.id}"
                if (seen.add(key)) {
                    val artistsStr = t.artists.joinToString(", ") { it.name }.ifBlank { "Локальный файл" }
                    val playlistRef = playlistIndex?.findForLocalTrack(t)
                    val contextLabel = playlistRef?.let { "Плейлист «${it.title}»" }
                        ?: t.albums.firstOrNull()?.title?.takeIf { it.isNotBlank() }
                        ?: "На диске"
                    SearchSuggestion(
                        title = t.title,
                        type = SearchSuggestionType.LOCAL_TRACK,
                        subtitle = "$artistsStr • $contextLabel",
                        localTrack = t,
                        playlist = playlistRef,
                    )
                } else null
            }
            .toList()
    } else emptyList()

    val onlineMatches = results.asSequence().mapNotNull { result ->
        when (result.type) {
            "artist" -> result.artist?.takeIf { it.id.isNotBlank() && it.name.isNotBlank() }?.let {
                if (seen.add("artist:${it.id}")) {
                    SearchSuggestion(
                        title = it.name,
                        type = SearchSuggestionType.ARTIST,
                        artist = it,
                        subtitle = formatArtistSubtitle(it)
                    )
                } else null
            }
            "track" -> result.track?.takeIf { it.id.isNotBlank() && it.title.isNotBlank() }?.let {
                if (seen.add("track:${it.id}")) {
                    val playlistRef = playlistIndex?.findForOnlineTrack(it)
                    val baseSubtitle = formatTrackSubtitle(it)
                    val fullSubtitle = if (playlistRef != null) {
                        listOfNotNull(baseSubtitle, "Плейлист «${playlistRef.title}»").joinToString(" • ")
                    } else {
                        baseSubtitle
                    }
                    SearchSuggestion(
                        title = it.title,
                        type = SearchSuggestionType.TRACK,
                        track = it,
                        subtitle = fullSubtitle,
                        playlist = playlistRef,
                    )
                } else null
            }
            else -> null
        }
    }.toList()

    val combinedMatches = (localMatches + onlineMatches).take(4)
    return combinedMatches + SearchSuggestion(text, SearchSuggestionType.QUERY)
}
