package io.github.audiz.external

const val YOUTUBE_TRACK_PREFIX = "yt:"
const val SOUNDCLOUD_TRACK_PREFIX = "sc:"

fun isYouTubeTrackId(trackId: String?): Boolean =
    trackId != null && trackId.startsWith(YOUTUBE_TRACK_PREFIX) && trackId.length > YOUTUBE_TRACK_PREFIX.length

fun isSoundCloudTrackId(trackId: String?): Boolean =
    trackId != null && trackId.startsWith(SOUNDCLOUD_TRACK_PREFIX) && trackId.length > SOUNDCLOUD_TRACK_PREFIX.length

fun isExternalTrackId(trackId: String?): Boolean =
    isYouTubeTrackId(trackId) || isSoundCloudTrackId(trackId)

fun extractYouTubeVideoId(trackId: String?): String? =
    if (isYouTubeTrackId(trackId)) trackId!!.removePrefix(YOUTUBE_TRACK_PREFIX) else null

fun extractSoundCloudTrackId(trackId: String?): String? =
    if (isSoundCloudTrackId(trackId)) trackId!!.removePrefix(SOUNDCLOUD_TRACK_PREFIX) else null

fun makeYouTubeTrackId(videoId: String): String = "$YOUTUBE_TRACK_PREFIX$videoId"

fun makeSoundCloudTrackId(id: String): String = "$SOUNDCLOUD_TRACK_PREFIX$id"

fun isExternalMediaUrl(url: String): Boolean {
    val lower = url.lowercase()
    return "googlevideo.com" in lower ||
        "youtube.com" in lower ||
        "youtu.be" in lower ||
        "ytimg.com" in lower ||
        "googleusercontent.com" in lower ||
        "ggpht.com" in lower ||
        "soundcloud.com" in lower ||
        "sndcdn.com" in lower ||
        lower.startsWith("sc-hls:") ||
        lower.startsWith("yt-hls:")
}
