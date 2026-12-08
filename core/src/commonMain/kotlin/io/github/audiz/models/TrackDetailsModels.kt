package io.github.audiz.models

enum class WikiSubject(val label: String) {
    SONG("О песне"),
    ARTIST("Об исполнителе"),
}

data class TrackWikiSummary(
    val title: String,
    val extract: String,
    val sourceUrl: String? = null,
    val sourceName: String,
    val subject: WikiSubject,
)

data class TrackR128Info(
    val integratedLoudness: Double,
    val truePeak: Double,
)

data class SimilarArtistSummary(
    val id: Long,
    val name: String,
    val coverUri: String? = null,
)

data class TrackExtendedInfo(
    val trackId: String? = null,
    val title: String,
    val version: String? = null,
    val artists: List<FullArtistInfo> = emptyList(),
    val artistName: String = "",
    val coverUri: String? = null,
    val albumId: Long? = null,
    val albumTitle: String? = null,
    val albumYear: Int? = null,
    val releaseDate: String? = null,
    val genre: String? = null,
    val trackPosition: Int? = null,
    val albumTrackCount: Int? = null,
    val labels: List<String> = emptyList(),
    val isExplicit: Boolean = false,
    val durationMs: Long = 0L,
    val bitrate: Int? = null,
    val fileSizeBytes: Long? = null,
    val r128: TrackR128Info? = null,
    val localFilePath: String? = null,
    val playlists: List<String> = emptyList(),
    val wikiSummary: TrackWikiSummary? = null,
    val similarTracks: List<FullTrackInfo> = emptyList(),
    val similarArtists: List<SimilarArtistSummary> = emptyList(),
)
