package io.github.audiz.external.youtube

import io.github.audiz.models.DownloadedTrackAudio
import io.github.audiz.network.ProxySettings

actual object PlatformYouTubeExtractor {
    actual fun isAvailable(): Boolean = false
    actual suspend fun downloadAudio(videoId: String, proxy: ProxySettings?): DownloadedTrackAudio? = null
}
