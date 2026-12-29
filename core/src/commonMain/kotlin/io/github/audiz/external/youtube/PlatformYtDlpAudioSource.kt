package io.github.audiz.external.youtube

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.math.roundToLong

data class YtDlpResolvedAudio(
    val url: String,
    val userAgent: String,
    val headers: Map<String, String>,
    val codec: String,
    val bitrateKbps: Int?,
    val contentLengthBytes: Long,
    val durationMs: Long,
)

expect object PlatformYtDlpAudioSource {
    val isSupportedOnPlatform: Boolean
    fun detectBinaryPath(configuredPath: String): String?
    suspend fun resolveAudioStream(
        videoId: String,
        configuredPath: String,
        proxyUrl: String?,
    ): YtDlpResolvedAudio
}

internal object YtDlpOutputParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

    fun parseJson(rawJson: String): YtDlpResolvedAudio {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val url = root["url"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("yt-dlp не вернул прямой URL аудиопотока")
        val headersObj = root["http_headers"] as? JsonObject
        val headers = buildMap {
            headersObj?.forEach { (k, v) ->
                val text = v.jsonPrimitive.contentOrNull?.trim()
                if (!text.isNullOrEmpty()) put(k, text)
            }
        }
        val userAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
            ?: DEFAULT_UA
        val ext = root["ext"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val acodec = root["acodec"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val codec = when {
            ext == "m4a" || ext == "mp4" || acodec.startsWith("mp4a") || "aac" in acodec -> "aac"
            ext == "webm" || "opus" in acodec -> "opus"
            ext == "mp3" -> "mp3"
            else -> "aac"
        }
        val abr = root["abr"]?.jsonPrimitive?.doubleOrNull?.toInt()?.takeIf { it > 0 }
            ?: root["tbr"]?.jsonPrimitive?.doubleOrNull?.toInt()?.takeIf { it > 0 }
            ?: root["abr"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
        val filesize = root["filesize"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L }
            ?: root["filesize_approx"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L }
            ?: 0L
        val durationSec = root["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val durationMs = if (durationSec > 0.0) (durationSec * 1000.0).roundToLong() else 0L

        return YtDlpResolvedAudio(
            url = url,
            userAgent = userAgent,
            headers = headers,
            codec = codec,
            bitrateKbps = abr,
            contentLengthBytes = filesize,
            durationMs = durationMs,
        )
    }
}
