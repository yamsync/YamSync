package io.github.youtubeextractor

import io.github.youtubeextractor.api.YouTubeExtractor
import io.github.youtubeextractor.api.YouTubeExtractorConfig
import io.github.youtubeextractor.api.YouTubeLogger
import io.github.youtubeextractor.api.YouTubeProxyConfig
import io.github.youtubeextractor.api.YouTubeProxyType
import kotlinx.coroutines.runBlocking
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertTrue

class LiveYouTubeSmokeTest {

    private fun envProxy(): YouTubeProxyConfig? {
        val raw = System.getenv("https_proxy")
            ?: System.getenv("HTTPS_PROXY")
            ?: System.getenv("http_proxy")
            ?: System.getenv("HTTP_PROXY")
            ?: return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        val port = uri.port.takeIf { it > 0 } ?: return null
        val type = if (uri.scheme?.lowercase()?.startsWith("socks") == true) {
            YouTubeProxyType.SOCKS5
        } else {
            YouTubeProxyType.HTTP
        }
        return YouTubeProxyConfig(type = type, host = host, port = port)
    }

    @Test
    fun extractsAndDownloadsRealYouTubeTrackWithoutSystemYtDlp() = runBlocking {
        if (System.getProperty("runLiveYouTubeTest") != "true") return@runBlocking

        val proxy = envProxy()
        val logger = YouTubeLogger { level, tag, msg ->
            println("[LIVE_SMOKE][$level][$tag] $msg")
        }

        val visionOs = YouTubeExtractor.create(
            YouTubeExtractorConfig(
                proxy = proxy,
                clientOrder = listOf("visionos"),
                logger = logger,
            )
        )
        try {
            val t0 = System.currentTimeMillis()
            val audio = visionOs.downloadAudio("dQw4w9WgXcQ")
            println("[LIVE_SMOKE] visionos OK in ${System.currentTimeMillis() - t0}ms: bytes=${audio.bytes.size}, codec=${audio.codec}")
            assertTrue(audio.bytes.size > 1_000_000)
        } finally {
            visionOs.close()
        }

        val tvSamsung = YouTubeExtractor.create(
            YouTubeExtractorConfig(
                proxy = proxy,
                clientOrder = listOf("tv_samsung"),
                logger = logger,
            )
        )
        try {
            val t0 = System.currentTimeMillis()
            val stream = tvSamsung.resolveBestAudioStream("dQw4w9WgXcQ")
            println("[LIVE_SMOKE] tv_samsung resolved in ${System.currentTimeMillis() - t0}ms: ${stream.codec} ${stream.bitrateKbps}kbps size=${stream.contentLengthBytes}")
            assertTrue(stream.contentLengthBytes > 1_000_000)
        } finally {
            tvSamsung.close()
        }
    }
}
