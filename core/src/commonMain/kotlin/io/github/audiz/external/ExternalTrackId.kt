package io.github.audiz.external

const val YOUTUBE_TRACK_PREFIX = "yt:"

fun isYouTubeTrackId(trackId: String?): Boolean =
    trackId != null && trackId.startsWith(YOUTUBE_TRACK_PREFIX) && trackId.length > YOUTUBE_TRACK_PREFIX.length

fun isExternalTrackId(trackId: String?): Boolean = isYouTubeTrackId(trackId)

fun extractYouTubeVideoId(trackId: String?): String? =
    if (isYouTubeTrackId(trackId)) trackId!!.removePrefix(YOUTUBE_TRACK_PREFIX) else null

fun makeYouTubeTrackId(videoId: String): String = "$YOUTUBE_TRACK_PREFIX$videoId"

fun isExternalMediaUrl(url: String): Boolean {
    val lower = url.lowercase()
    return "googlevideo.com" in lower ||
        "youtube.com" in lower ||
        "youtu.be" in lower ||
        "ytimg.com" in lower ||
        "googleusercontent.com" in lower ||
        "ggpht.com" in lower
}
