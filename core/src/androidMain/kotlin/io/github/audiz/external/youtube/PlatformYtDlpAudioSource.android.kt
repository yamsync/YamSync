package io.github.audiz.external.youtube

actual object PlatformYtDlpAudioSource {
    actual val isSupportedOnPlatform: Boolean = false

    actual fun detectBinaryPath(configuredPath: String): String? = null

    actual suspend fun resolveAudioStream(
        videoId: String,
        configuredPath: String,
        proxyUrl: String?,
    ): YtDlpResolvedAudio {
        throw UnsupportedOperationException(
            "yt-dlp недоступен на Android. Настройте URL YouTube Gateway (proxy-pool) в Настройках → Сеть."
        )
    }
}
