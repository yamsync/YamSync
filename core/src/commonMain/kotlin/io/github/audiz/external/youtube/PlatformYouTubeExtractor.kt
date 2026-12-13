package io.github.audiz.external.youtube

import io.github.audiz.models.DownloadedTrackAudio
import io.github.audiz.network.ProxySettings

expect object PlatformYouTubeExtractor {
    fun isAvailable(): Boolean
    suspend fun downloadAudio(videoId: String, proxy: ProxySettings?): DownloadedTrackAudio?
}
