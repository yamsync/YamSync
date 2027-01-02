package io.github.audiz.external

enum class RemoteAudioResolveMode(val code: Int) {
    OFF(0),
    FALLBACK_ONLY(1),
    PREFER(2);

    val isEnabled: Boolean
        get() = this != OFF

    companion object {
        fun fromCode(code: Int): RemoteAudioResolveMode = when (code) {
            1 -> FALLBACK_ONLY
            2 -> PREFER
            else -> OFF
        }
    }
}

data class RemoteResolvedAudioStream(
    val streamUrl: String,
    val coverUrl: String? = null,
    val codec: String = "mp3",
    val bitrateKbps: Int? = null,
    val contentLength: Long,
    val expiresAtSec: Long? = null,
)

interface RemoteAudioStreamResolver {
    fun mode(): RemoteAudioResolveMode

    suspend fun resolveForTrack(
        trackId: String,
        forceRefresh: Boolean = false,
    ): RemoteResolvedAudioStream?

    suspend fun reportDeadStream(trackId: String, failedUrl: String)
}
