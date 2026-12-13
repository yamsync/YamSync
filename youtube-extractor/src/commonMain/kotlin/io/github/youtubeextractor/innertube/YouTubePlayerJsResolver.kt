package io.github.youtubeextractor.innertube

import io.github.youtubeextractor.api.YouTubeExtractionException
import io.github.youtubeextractor.api.YouTubeLogger
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal data class ResolvedClientConfig(
    val playerUrl: String?,
    val signatureTimestamp: Int?,
    val visitorData: String?,
    val apiKey: String?,
    val innertubeContextClient: JsonObject?,
)

internal class YouTubePlayerJsResolver(
    private val getHttpClient: () -> HttpClient,
    private val logger: YouTubeLogger? = null,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val mutex = Mutex()

    private val playerCodeCache = LinkedHashMap<String, String>()
    private val stsCache = LinkedHashMap<String, Int>()
    private var lastKnownRawPlayerPath: String? = null
    private var cachedVisitorData: String? = null

    suspend fun resolveForClient(profile: YouTubeClientProfile): ResolvedClientConfig {
        var rawPlayerPath: String? = null
        var ytcfgVisitorData: String? = null
        var ytcfgApiKey: String? = null
        var ytcfgSts: Int? = null
        var ytcfgClientObj: JsonObject? = null

        val configUrl = profile.configUrl
        if (configUrl != null) {
            val ytcfg = fetchYtcfg(configUrl, profile.userAgent)
            if (ytcfg != null) {
                rawPlayerPath = extractRawPlayerPath(ytcfg)
                if (rawPlayerPath != null) {
                    lastKnownRawPlayerPath = rawPlayerPath
                }
                ytcfgVisitorData = ytcfg["VISITOR_DATA"]?.jsonPrimitive?.contentOrNull
                    ?: ytcfg["INNERTUBE_CONTEXT"]?.jsonObject
                        ?.get("client")?.jsonObject
                        ?.get("visitorData")?.jsonPrimitive?.contentOrNull
                ytcfgVisitorData?.takeIf { it.isNotBlank() }?.let { cachedVisitorData = it }

                ytcfgApiKey = ytcfg["INNERTUBE_API_KEY"]?.jsonPrimitive?.contentOrNull
                ytcfgSts = ytcfg["STS"]?.jsonPrimitive?.intOrNull
                if (!profile.discardFetchedConfig) {
                    ytcfgClientObj = ytcfg["INNERTUBE_CONTEXT"]?.jsonObject?.get("client")?.jsonObject
                }
            }
        }

        if (!profile.requireJsPlayer) {
            return ResolvedClientConfig(
                playerUrl = null,
                signatureTimestamp = ytcfgSts,
                visitorData = ytcfgVisitorData ?: cachedVisitorData,
                apiKey = ytcfgApiKey,
                innertubeContextClient = ytcfgClientObj,
            )
        }

        val effectiveRawPath = rawPlayerPath
            ?: lastKnownRawPlayerPath
            ?: fetchPlayerPathFromIframeApi(profile.userAgent)?.also { lastKnownRawPlayerPath = it }

        val playerUrl = effectiveRawPath?.let { constructPlayerUrl(it, profile.forceStsSuffix) }
        val sts = ytcfgSts ?: playerUrl?.let { extractSignatureTimestamp(it, profile.userAgent) }

        return ResolvedClientConfig(
            playerUrl = playerUrl,
            signatureTimestamp = sts,
            visitorData = ytcfgVisitorData ?: cachedVisitorData,
            apiKey = ytcfgApiKey,
            innertubeContextClient = ytcfgClientObj,
        )
    }

    suspend fun getPlayerCode(playerUrl: String, userAgent: String = DEFAULT_WEB_UA): String {
        val key = playerCacheKey(playerUrl)
        mutex.withLock {
            playerCodeCache[key]?.let { return it }
        }
        val response = getHttpClient().get(playerUrl) {
            header(HttpHeaders.UserAgent, userAgent)
        }
        if (!response.status.isSuccess()) {
            throw YouTubeExtractionException("Не удалось скачать player.js ($key): HTTP ${response.status.value}")
        }
        val code = response.bodyAsText()
        if (code.isBlank()) {
            throw YouTubeExtractionException("Пустой player.js для $key")
        }
        mutex.withLock {
            putBounded(playerCodeCache, key, code, MAX_PLAYER_CACHE)
        }
        return code
    }

    private suspend fun extractSignatureTimestamp(playerUrl: String, userAgent: String): Int? {
        val key = playerCacheKey(playerUrl)
        mutex.withLock {
            stsCache[key]?.let { return it }
        }
        val code = runCatching { getPlayerCode(playerUrl, userAgent) }.getOrNull() ?: return null
        val sts = extractStsFromPlayerCode(code) ?: return null
        mutex.withLock {
            putBounded(stsCache, key, sts, MAX_PLAYER_CACHE)
        }
        return sts
    }

    private suspend fun fetchYtcfg(url: String, userAgent: String): JsonObject? {
        return runCatching {
            val response = getHttpClient().get(url) {
                header(HttpHeaders.UserAgent, userAgent)
                header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9")
            }
            if (!response.status.isSuccess()) {
                logger?.log(YouTubeLogger.Level.WARN, TAG, "ytcfg HTTP ${response.status.value} для $url")
                return@runCatching null
            }
            val html = response.bodyAsText()
            val ytcfgJson = extractYtcfgJson(html) ?: return@runCatching null
            json.parseToJsonElement(ytcfgJson).jsonObject
        }.getOrNull()
    }

    private suspend fun fetchPlayerPathFromIframeApi(userAgent: String): String? {
        return runCatching {
            val response = getHttpClient().get(IFRAME_API_URL) {
                header(HttpHeaders.UserAgent, userAgent)
            }
            if (!response.status.isSuccess()) return@runCatching null
            val body = response.bodyAsText().replace("\\/", "/")
            PLAYER_ID_REGEX.find(body)?.let { match ->
                "/s/player/${match.groupValues[1]}/player_ias.vflset/en_US/base.js"
            }
        }.getOrNull()
    }

    private fun <K, V> putBounded(map: LinkedHashMap<K, V>, key: K, value: V, maxSize: Int) {
        if (map.size >= maxSize && !map.containsKey(key)) {
            val oldest = map.keys.firstOrNull()
            if (oldest != null) map.remove(oldest)
        }
        map[key] = value
    }

    companion object {
        private const val TAG = "PlayerJsResolver"
        private const val YOUTUBE_BASE = "https://www.youtube.com"
        private const val IFRAME_API_URL = "https://www.youtube.com/iframe_api"
        private const val DEFAULT_WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
        private const val MAX_PLAYER_CACHE = 8

        private val YTCFG_SET_REGEX = Regex("""ytcfg\.set\s*\(\s*""")
        private val PLAYER_ID_REGEX = Regex("""/s/player/([a-fA-F0-9]{8,})/""")
        private val STS_REGEX = Regex("""(?:signatureTimestamp|sts)\s*:\s*([0-9]{5,8})""")

        internal fun extractYtcfgJson(html: String): String? {
            val match = YTCFG_SET_REGEX.find(html) ?: return null
            val start = match.range.last + 1
            if (start >= html.length || html[start] != '{') return null

            var depth = 0
            var inString = false
            var escaped = false
            for (i in start until html.length) {
                val ch = html[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                    continue
                }
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return html.substring(start, i + 1)
                        }
                    }
                }
            }
            return null
        }

        internal fun extractRawPlayerPath(ytcfg: JsonObject): String? {
            ytcfg["PLAYER_JS_URL"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?.let { return it }

            val configs = ytcfg["WEB_PLAYER_CONTEXT_CONFIGS"]?.jsonObject ?: return null
            for (value in configs.values) {
                val obj = value as? JsonObject ?: continue
                val jsUrl = obj["jsUrl"]?.jsonPrimitive?.contentOrNull
                if (!jsUrl.isNullOrBlank()) return jsUrl
            }
            return null
        }

        internal fun extractPlayerId(playerUrl: String): String? =
            PLAYER_ID_REGEX.find(playerUrl)?.groupValues?.getOrNull(1)

        internal fun constructPlayerUrl(rawPlayerUrl: String, forceStsSuffix: String?): String {
            if (forceStsSuffix == "001") {
                val playerId = extractPlayerId(rawPlayerUrl)
                if (playerId != null) {
                    return "$YOUTUBE_BASE/s/player/$playerId/player_ias_tcl.vflset/en_US/base.js"
                }
            }
            val normalized = rawPlayerUrl.trim()
            return when {
                normalized.startsWith("https://") -> normalized
                normalized.startsWith("http://") -> "https://" + normalized.removePrefix("http://")
                normalized.startsWith("//") -> "https:$normalized"
                normalized.startsWith("/") -> "$YOUTUBE_BASE$normalized"
                else -> "$YOUTUBE_BASE/$normalized"
            }
        }

        internal fun playerCacheKey(playerUrl: String): String {
            val id = extractPlayerId(playerUrl) ?: return playerUrl
            val pathPart = playerUrl.substringAfter("/s/player/$id/", "")
                .removeSuffix(".js")
                .replace(Regex("""[^a-zA-Z0-9]+"""), "_")
                .trim('_')
            return if (pathPart.isNotEmpty()) "$id-$pathPart" else id
        }

        internal fun extractStsFromPlayerCode(code: String): Int? =
            STS_REGEX.find(code)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }
}
