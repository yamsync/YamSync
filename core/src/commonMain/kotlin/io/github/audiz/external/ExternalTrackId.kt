package io.github.audiz.external

const val YOUTUBE_TRACK_PREFIX = "yt:"
const val YOUTUBE_ARTIST_PREFIX = "yt:artist:"
const val YOUTUBE_BROWSE_PREFIX = "yt:browse:"
const val SOUNDCLOUD_TRACK_PREFIX = "sc:"

fun isYouTubeTrackId(trackId: String?): Boolean =
    trackId != null && trackId.startsWith(YOUTUBE_TRACK_PREFIX) && trackId.length > YOUTUBE_TRACK_PREFIX.length

fun isYouTubeArtistId(artistId: String?): Boolean =
    artistId != null && artistId.startsWith(YOUTUBE_ARTIST_PREFIX) && artistId.length > YOUTUBE_ARTIST_PREFIX.length

fun isYouTubeBrowseId(browseUuid: String?): Boolean =
    browseUuid != null && browseUuid.startsWith(YOUTUBE_BROWSE_PREFIX) && browseUuid.length > YOUTUBE_BROWSE_PREFIX.length

fun isYouTubeAlbumBrowseId(browseUuid: String?): Boolean =
    extractYouTubeBrowseId(browseUuid)?.startsWith("MPREb_") == true

fun isSoundCloudTrackId(trackId: String?): Boolean =
    trackId != null && trackId.startsWith(SOUNDCLOUD_TRACK_PREFIX) && trackId.length > SOUNDCLOUD_TRACK_PREFIX.length

fun isExternalTrackId(trackId: String?): Boolean =
    isYouTubeTrackId(trackId) || isSoundCloudTrackId(trackId)

fun extractYouTubeVideoId(trackId: String?): String? =
    if (isYouTubeTrackId(trackId)) trackId!!.removePrefix(YOUTUBE_TRACK_PREFIX) else null

fun extractYouTubeArtistId(artistId: String?): String? =
    if (isYouTubeArtistId(artistId)) artistId!!.removePrefix(YOUTUBE_ARTIST_PREFIX) else null

fun extractYouTubeBrowseId(browseUuid: String?): String? =
    if (isYouTubeBrowseId(browseUuid)) browseUuid!!.removePrefix(YOUTUBE_BROWSE_PREFIX) else null

fun extractSoundCloudTrackId(trackId: String?): String? =
    if (isSoundCloudTrackId(trackId)) trackId!!.removePrefix(SOUNDCLOUD_TRACK_PREFIX) else null

/**
 * Приводит идентификатор трека к каноническому ключу без потери префиксов `yt:`/`sc:` и локальных путей.
 */
fun normalizeCanonicalTrackId(trackId: String): String {
    val trimmed = trackId.trim()
    if (trimmed.isBlank()) return ""
    if (trimmed.startsWith("local:") || trimmed.contains('/') || trimmed.contains('\\')) {
        return "local:${trimmed.removePrefix("local:")}"
    }
    return when {
        isYouTubeTrackId(trimmed) -> {
            val videoId = trimmed.removePrefix(YOUTUBE_TRACK_PREFIX).substringBefore(":")
            "$YOUTUBE_TRACK_PREFIX$videoId"
        }
        isSoundCloudTrackId(trimmed) -> {
            val scId = trimmed.removePrefix(SOUNDCLOUD_TRACK_PREFIX).substringBefore(":")
            "$SOUNDCLOUD_TRACK_PREFIX$scId"
        }
        else -> trimmed.substringBefore(":")
    }
}

fun makeYouTubeTrackId(videoId: String): String = "$YOUTUBE_TRACK_PREFIX$videoId"

fun makeYouTubeArtistId(browseId: String): String = "$YOUTUBE_ARTIST_PREFIX$browseId"

fun makeYouTubeBrowseId(browseId: String): String = "$YOUTUBE_BROWSE_PREFIX$browseId"

fun makeSoundCloudTrackId(id: String): String = "$SOUNDCLOUD_TRACK_PREFIX$id"

// mqdefault (320x180, 16:9) avoids the baked-in top/bottom black bars of hqdefault (4:3)
// so square center-crop matches YouTube Music artwork cleanly and is available for every video.
fun defaultYouTubeCoverUrl(trackId: String?): String? {
    val raw = extractYouTubeVideoId(trackId)?.trim() ?: return null
    if (raw.isEmpty() || raw.startsWith("artist:") || raw.startsWith("browse:")) return null
    val videoId = raw.substringBefore(':').trim()
    if (videoId.isEmpty() || !videoId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
    return "https://i.ytimg.com/vi/$videoId/mqdefault.jpg"
}

fun resolveTrackCoverUri(coverUri: String?, trackId: String?): String? =
    coverUri?.trim()?.takeIf { it.isNotEmpty() } ?: defaultYouTubeCoverUrl(trackId)

fun isYouTubeMediaUrl(url: String): Boolean {
    val lower = url.lowercase()
    return "googlevideo.com" in lower ||
        "youtube.com" in lower ||
        "youtu.be" in lower ||
        "ytimg.com" in lower ||
        "googleusercontent.com" in lower ||
        "ggpht.com" in lower ||
        lower.startsWith("yt-hls:")
}

fun isSoundCloudMediaUrl(url: String): Boolean {
    val lower = url.lowercase()
    return "soundcloud.com" in lower ||
        "sndcdn.com" in lower ||
        lower.startsWith("sc-hls:")
}

fun isExternalMediaUrl(url: String): Boolean =
    isYouTubeMediaUrl(url) || isSoundCloudMediaUrl(url)
