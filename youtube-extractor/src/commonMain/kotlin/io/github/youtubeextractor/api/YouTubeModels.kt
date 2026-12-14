package io.github.youtubeextractor.api

enum class AudioCodec(val extension: String) {
    AAC("m4a"),
    OPUS("opus"),
    MP3("mp3"),
    UNKNOWN("bin"),
}

enum class StreamProtocol {
    HTTPS,
    HLS,
}

data class AudioStream(
    val url: String,
    val userAgent: String,
    val codec: AudioCodec,
    val bitrateKbps: Int?,
    val contentLengthBytes: Long,
    val itag: Int?,
    val protocol: StreamProtocol,
    val clientName: String,
    val poTokenApplied: Boolean = false,
    val loudnessDb: Double? = null,
    val durationMs: Long = 0L,
)

data class ExtractedVideo(
    val videoId: String,
    val title: String?,
    val durationMs: Long,
    val streams: List<AudioStream>,
    val loudnessDb: Double? = null,
)

data class DownloadedAudio(
    val bytes: ByteArray,
    val codec: AudioCodec,
    val bitrateKbps: Int?,
    val stream: AudioStream,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DownloadedAudio) return false
        return bytes.contentEquals(other.bytes) &&
            codec == other.codec &&
            bitrateKbps == other.bitrateKbps &&
            stream == other.stream
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + codec.hashCode()
        result = 31 * result + (bitrateKbps ?: 0)
        result = 31 * result + stream.hashCode()
        return result
    }
}

class YouTubeExtractionException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
