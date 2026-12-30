package io.github.audiz.external.youtube

import io.github.audiz.core.CoreLogger
import io.github.audiz.external.extractYouTubeArtistId
import io.github.audiz.external.extractYouTubeBrowseId
import io.github.audiz.models.DownloadedTrackAudio
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.SearchResults
import io.github.audiz.models.TrackInfo
import io.github.audiz.models.TrackStreamMeta
import io.github.audiz.models.YouTubeArtistReleasesResult
import io.github.audiz.network.ProxySettings
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class YouTubeMusicClient(
    private val getHttpClient: () -> HttpClient,
    private val getProxySettings: () -> ProxySettings = { ProxySettings() },
    private val onRotatePlaybackConnection: () -> Unit = {},
    gatewayHttpClient: (() -> HttpClient)? = null,
) {
    internal enum class RadioClientKind(val label: String) {
        WEB_REMIX("WEB_REMIX"),
    }

    @kotlin.concurrent.Volatile
    private var cachedVisitorData: String? = null

    private val gatewayClient = YouTubeGatewayClient(
        getProxySettings = getProxySettings,
        customHttpClient = gatewayHttpClient,
    )

    private val streamCacheMutex = Mutex()
    private val ytDlpStreamsByUrl = LinkedHashMap<String, CachedYtDlpStream>()
    private val ytDlpUrlReplacements = LinkedHashMap<String, String>()

    private data class CachedYtDlpStream(
        val videoId: String,
        val userAgent: String,
        val codec: String,
        val bitrateKbps: Int?,
        val totalSizeBytes: Long,
    )

    val isGatewayConfigured: Boolean
        get() = gatewayClient.isConfigured()

    fun setManagedGatewayAuthProvider(provider: ManagedYouTubeGatewayAuthProvider?) {
        gatewayClient.setManagedAuthProvider(provider)
    }

    fun isGatewayStreamUrl(url: String): Boolean = gatewayClient.isGatewayUrl(url)

    fun onProxyChanged() {
        cachedVisitorData = null
        ytDlpStreamsByUrl.clear()
        ytDlpUrlReplacements.clear()
        gatewayClient.close()
    }

    fun userAgentForUrl(url: String): String =
        ytDlpStreamsByUrl[url]?.userAgent ?: WEB_USER_AGENT

    fun resolveCurrentUrl(originalUrl: String): String {
        var current = originalUrl
        repeat(4) {
            val next = ytDlpUrlReplacements[current] ?: return current
            current = next
        }
        return current
    }

    suspend fun fetchGatewayRange(streamUrl: String, startByte: Long, endByte: Long): ByteArray =
        gatewayClient.fetchStreamRange(streamUrl, startByte, endByte)

    suspend fun fetchGatewayImage(originalUrl: String): ByteArray? =
        gatewayClient.fetchImageBytes(originalUrl)

    suspend fun refreshStreamUrl(failedUrl: String): String? {
        if (isGatewayConfigured) return null
        val entry = streamCacheMutex.withLock { ytDlpStreamsByUrl[failedUrl] } ?: return null
        val settings = getProxySettings().normalized()
        if (!PlatformYtDlpAudioSource.isSupportedOnPlatform || !settings.ytDlpEnabled) return null

        return try {
            val resolved = PlatformYtDlpAudioSource.resolveAudioStream(
                videoId = entry.videoId,
                configuredPath = settings.ytDlpPath,
                proxyUrl = settings.toProxyUrl(),
            )
            streamCacheMutex.withLock {
                putBounded(
                    ytDlpStreamsByUrl,
                    resolved.url,
                    entry.copy(userAgent = resolved.userAgent),
                    MAX_CACHED_STREAMS,
                )
                putBounded(ytDlpUrlReplacements, failedUrl, resolved.url, MAX_CACHED_STREAMS)
            }
            resolved.url
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.w(TAG, "refreshStreamUrl(yt-dlp) failed for ${entry.videoId}: ${e.message}")
            null
        }
    }

    suspend fun getTrackStreamMeta(videoId: String): TrackStreamMeta {
        val cleanVideoId = videoId.removePrefix("yt:").substringBefore(":").trim()
        if (isGatewayConfigured) {
            return gatewayClient.getTrackStreamMeta(cleanVideoId)
        }
        val settings = getProxySettings().normalized()
        if (!PlatformYtDlpAudioSource.isSupportedOnPlatform) {
            throw IllegalStateException(
                "Для воспроизведения YouTube укажите адрес YouTube Gateway (proxy-pool) в Настройках → Сеть."
            )
        }
        if (!settings.ytDlpEnabled) {
            throw IllegalStateException(
                "Настройте YouTube Gateway (proxy-pool) или включите локальный yt-dlp в Настройках → Сеть."
            )
        }
        return resolveViaYtDlp(cleanVideoId, settings)
    }

    suspend fun downloadTrackAudio(videoId: String): DownloadedTrackAudio {
        val cleanVideoId = videoId.removePrefix("yt:").substringBefore(":").trim()
        if (isGatewayConfigured) {
            return gatewayClient.downloadTrackAudio(cleanVideoId)
        }
        val meta = getTrackStreamMeta(cleanVideoId)
        val total = meta.totalSizeBytes
        val output = ByteArray(total.toInt())
        var offset = 0L
        var activeUrl = meta.directUrl
        val chunkSize = 256L * 1024L

        while (offset < total) {
            val end = minOf(offset + chunkSize - 1L, total - 1L)
            var bytes: ByteArray? = null
            for (attempt in 1..3) {
                val requestUrl = appendRangeQuery(activeUrl, offset, end)
                val resp = getHttpClient().get(requestUrl) {
                    header(HttpHeaders.UserAgent, userAgentForUrl(activeUrl))
                }
                if (resp.status.isSuccess()) {
                    bytes = resp.bodyAsBytes()
                    break
                }
                if (resp.status == HttpStatusCode.Forbidden && attempt < 3) {
                    val refreshed = refreshStreamUrl(activeUrl)
                    if (refreshed != null) {
                        activeUrl = refreshed
                        continue
                    }
                }
                throw IllegalStateException("Ошибка загрузки аудио YouTube: HTTP ${resp.status.value}")
            }
            val chunk = bytes ?: break
            if (chunk.isEmpty()) break
            val copyLen = minOf(chunk.size, (total - offset).toInt())
            chunk.copyInto(output, destinationOffset = offset.toInt(), startIndex = 0, endIndex = copyLen)
            offset += copyLen
        }
        if (offset < total) {
            throw IllegalStateException("Загружено $offset из $total байт аудиопотока YouTube")
        }
        return DownloadedTrackAudio(
            result = output,
            type = meta.codec,
            bitrate = meta.bitrate,
            loudnessDb = meta.loudnessDb,
        )
    }

    internal fun currentRadioClientOrder(): List<RadioClientKind> = listOf(RadioClientKind.WEB_REMIX)

    suspend fun getRadioTracks(videoId: String, limit: Int = 25): List<FullTrackInfo> {
        val cleanVideoId = videoId.removePrefix("yt:").substringBefore(":").trim()
        if (cleanVideoId.isEmpty()) return emptyList()
        if (isGatewayConfigured) {
            return gatewayClient.getRadioTracks(cleanVideoId, limit)
        }

        val errors = mutableListOf<Pair<String, String>>()
        when (val result = tryWebRemixRadioEndpoint(cleanVideoId, limit)) {
            is RadioAttemptResult.Success -> {
                CoreLogger.d(
                    TAG,
                    "YouTube Radio (WEB_REMIX) OK для $cleanVideoId: ${result.tracks.size} треков (${result.bodyLength} байт)",
                )
                return result.tracks
            }
            is RadioAttemptResult.Failure -> {
                errors.add(RadioClientKind.WEB_REMIX.label to result.message)
                val isRateOrBlock = "403" in result.message || "429" in result.message
                if (isRateOrBlock) {
                    onRotatePlaybackConnection()
                    delay(RADIO_SORRY_RETRY_DELAY_MS)
                    when (val retryResult = tryWebRemixRadioEndpoint(cleanVideoId, limit)) {
                        is RadioAttemptResult.Success -> {
                            CoreLogger.i(
                                TAG,
                                "YouTube Radio (WEB_REMIX) OK после повтора для $cleanVideoId: ${retryResult.tracks.size} треков",
                            )
                            return retryResult.tracks
                        }
                        is RadioAttemptResult.Failure -> {
                            errors.add("${RadioClientKind.WEB_REMIX.label}#retry" to retryResult.message)
                            if ("403" in retryResult.message || "429" in retryResult.message) {
                                onRotatePlaybackConnection()
                            }
                        }
                    }
                }
            }
        }
        throw Exception(errors.joinToString("; ") { "${it.first}: ${it.second}" })
    }

    fun parseRadioResponse(
        bodyText: String,
        seedVideoId: String = "",
        limit: Int = 25,
    ): List<FullTrackInfo> = YouTubeMusicResponseParser.parseRadioResponse(
        bodyText = bodyText,
        seedVideoId = seedVideoId,
        limit = limit,
        onVisitorData = ::updateVisitorData,
    )

    suspend fun searchTracks(query: String, limit: Int = 25): List<TrackInfo> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (isGatewayConfigured) {
            return gatewayClient.searchTracks(trimmed, limit)
        }
        val bodyText = executeYouTubeMusicPost(SEARCH_URL, buildSearchPayload(trimmed))
        return parseSearchResponse(bodyText, limit)
    }

    suspend fun searchCatalog(query: String, limit: Int = 35): SearchResults {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return SearchResults(query = query, items = emptyList())
        if (isGatewayConfigured) {
            return gatewayClient.searchCatalog(trimmed, limit)
        }

        val (generalJson, songsJson) = coroutineScope {
            val generalDeferred = async {
                executeYouTubeMusicPost(SEARCH_URL, buildSearchPayload(trimmed))
            }
            val songsDeferred = async {
                runCatching {
                    executeYouTubeMusicPost(SEARCH_URL, buildSearchPayload(trimmed, SONGS_FILTER_PARAMS))
                }.getOrNull()
            }
            generalDeferred.await() to songsDeferred.await()
        }

        return parseSearchCatalog(
            generalJson = generalJson,
            songsJson = songsJson,
            query = trimmed,
            limit = limit,
        )
    }

    fun parseSearchResponse(rawJson: String, limit: Int = 25): List<TrackInfo> =
        YouTubeMusicResponseParser.parseSearchResponse(rawJson, limit, ::updateVisitorData)

    fun parseSearchCatalog(
        generalJson: String,
        songsJson: String?,
        query: String,
        limit: Int = 35,
    ): SearchResults = YouTubeMusicResponseParser.parseSearchCatalog(
        generalJson = generalJson,
        songsJson = songsJson,
        query = query,
        limit = limit,
        onVisitorData = ::updateVisitorData,
    )

    suspend fun getArtistTracks(artistId: String): Pair<List<String>, List<FullTrackInfo>> {
        if (isGatewayConfigured) {
            return gatewayClient.getArtistTracks(artistId)
        }
        val browseId = extractYouTubeArtistId(artistId) ?: artistId.removePrefix("yt:")
        if (browseId.isBlank()) return emptyList<String>() to emptyList()

        val bodyText = executeYouTubeMusicPost(BROWSE_URL, buildBrowsePayload(browseId))
        val parsed = YouTubeMusicResponseParser.parseArtistBrowse(bodyText, ::updateVisitorData)
        if (!parsed.topSongsBrowseId.isNullOrBlank()) {
            val topTracks = runCatching { getBrowseTracks(parsed.topSongsBrowseId) }.getOrNull()
            if (topTracks != null && topTracks.second.isNotEmpty()) {
                return topTracks
            }
        }
        val fullTracks = parsed.tracks.map { it.toFullTrackInfoWithAlbums() }
        return fullTracks.map { it.id } to fullTracks
    }

    suspend fun getBrowseTracks(browseUuidOrId: String): Pair<List<String>, List<FullTrackInfo>> {
        if (isGatewayConfigured) {
            return gatewayClient.getBrowseTracks(browseUuidOrId)
        }
        val browseId = extractYouTubeBrowseId(browseUuidOrId) ?: browseUuidOrId.removePrefix("yt:")
        if (browseId.isBlank()) return emptyList<String>() to emptyList()

        val bodyText = executeYouTubeMusicPost(BROWSE_URL, buildBrowsePayload(browseId))
        val tracks = parseBrowseTracks(bodyText).map { it.toFullTrackInfoWithAlbums() }
        return tracks.map { it.id } to tracks
    }

    fun parseBrowseTracks(rawJson: String): List<TrackInfo> =
        YouTubeMusicResponseParser.parseBrowseTracks(rawJson, ::updateVisitorData)

    suspend fun probeReachable(timeoutMs: Long = 3_000L): Boolean {
        if (isGatewayConfigured) {
            return gatewayClient.probeHealth(timeoutMs)
        }
        val settings = getProxySettings()
        if (!PlatformYtDlpAudioSource.isSupportedOnPlatform || !settings.ytDlpEnabled) {
            return false
        }
        if (PlatformYtDlpAudioSource.detectBinaryPath(settings.ytDlpPath) == null) {
            return false
        }
        return try {
            val result = withTimeoutOrNull(timeoutMs) {
                val response = getHttpClient().get("https://music.youtube.com/generate_204") {
                    header(HttpHeaders.UserAgent, WEB_USER_AGENT)
                }
                response.status.value in 200..399
            }
            result == true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            CoreLogger.w(TAG, "probeReachable: ошибка ${t::class.simpleName}: ${t.message}")
            false
        }
    }

    suspend fun resolveArtistBrowseId(artistName: String): String? {
        val clean = artistName.trim()
        if (clean.isBlank()) return null
        if (isGatewayConfigured) {
            return gatewayClient.resolveArtistBrowseId(clean)
        }
        val bodyText = executeYouTubeMusicPost(
            SEARCH_URL,
            buildSearchPayload(clean, params = SEARCH_ARTISTS_PARAMS),
        )
        val parsed = YouTubeMusicResponseParser.parseSearchSectionItems(bodyText, ::updateVisitorData)
        val first = parsed.artists.firstOrNull() ?: return null
        return extractYouTubeArtistId(first.id)
    }

    suspend fun getArtistReleases(
        artistBrowseId: String,
        artistName: String,
        minYear: Int,
    ): YouTubeArtistReleasesResult {
        if (isGatewayConfigured) {
            return gatewayClient.getArtistReleases(artistBrowseId, artistName, minYear)
        }
        val cleanId = extractYouTubeArtistId(artistBrowseId) ?: artistBrowseId.removePrefix("yt:").trim()
        if (cleanId.isBlank()) {
            return YouTubeArtistReleasesResult(artistBrowseId = cleanId, artistName = artistName)
        }
        val bodyText = executeYouTubeMusicPost(BROWSE_URL, buildBrowsePayload(cleanId))
        return YouTubeMusicResponseParser.parseArtistReleases(
            rawJson = bodyText,
            artistBrowseId = cleanId,
            artistName = artistName,
            minYear = minYear,
            onVisitorData = ::updateVisitorData,
        )
    }

    private suspend fun resolveViaYtDlp(videoId: String, settings: ProxySettings): TrackStreamMeta {
        val resolved = PlatformYtDlpAudioSource.resolveAudioStream(
            videoId = videoId,
            configuredPath = settings.ytDlpPath,
            proxyUrl = settings.toProxyUrl(),
        )
        var totalSize = resolved.contentLengthBytes
        if (totalSize <= 0L) {
            val probeUrl = appendRangeQuery(resolved.url, 0L, 0L)
            val resp = getHttpClient().get(probeUrl) {
                header(HttpHeaders.UserAgent, resolved.userAgent)
            }
            if (resp.status.isSuccess()) {
                totalSize = resp.headers[HttpHeaders.ContentRange]
                    ?.substringAfterLast('/')
                    ?.trim()
                    ?.toLongOrNull()
                    ?: resp.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                    ?: 0L
            }
        }
        if (totalSize <= 0L) {
            throw IllegalStateException("Не удалось определить размер аудиопотока yt-dlp для $videoId")
        }
        streamCacheMutex.withLock {
            putBounded(
                ytDlpStreamsByUrl,
                resolved.url,
                CachedYtDlpStream(
                    videoId = videoId,
                    userAgent = resolved.userAgent,
                    codec = resolved.codec,
                    bitrateKbps = resolved.bitrateKbps,
                    totalSizeBytes = totalSize,
                ),
                MAX_CACHED_STREAMS,
            )
        }
        return TrackStreamMeta(
            directUrl = resolved.url,
            aesKey = ByteArray(0),
            codec = resolved.codec,
            bitrate = resolved.bitrateKbps,
            totalSizeBytes = totalSize,
        )
    }

    private sealed interface RadioAttemptResult {
        data class Success(val tracks: List<FullTrackInfo>, val bodyLength: Int) : RadioAttemptResult
        data class Failure(val message: String) : RadioAttemptResult
    }

    private suspend fun tryWebRemixRadioEndpoint(
        cleanVideoId: String,
        limit: Int,
    ): RadioAttemptResult {
        return try {
            val bodyText = executeYouTubeMusicPost(
                url = NEXT_URL,
                payload = buildNextPayload(cleanVideoId, includeVisitorData = false),
                includeVisitorData = false,
            )
            val tracks = parseRadioResponse(bodyText, seedVideoId = cleanVideoId, limit = limit)
            if (tracks.isNotEmpty()) {
                RadioAttemptResult.Success(tracks = tracks, bodyLength = bodyText.length)
            } else {
                cachedVisitorData = null
                val keysPreview = YouTubeMusicResponseParser.extractTopLevelKeysPreview(bodyText)
                val msg = "HTTP 200 (0 треков, ${bodyText.length} байт, keys=[$keysPreview])"
                CoreLogger.w(TAG, "YouTube Radio (WEB_REMIX) вернул пустой ответ для $cleanVideoId: $msg")
                RadioAttemptResult.Failure(msg)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message?.trim().orEmpty().ifBlank { e::class.simpleName ?: "ошибка запроса" }
            if ("403" in msg || "sorry" in msg.lowercase()) {
                cachedVisitorData = null
            }
            RadioAttemptResult.Failure(msg)
        }
    }

    private suspend fun executeYouTubeMusicPost(
        url: String,
        payload: JsonObject,
        includeVisitorData: Boolean = true,
    ): String {
        val visitorData = if (includeVisitorData) cachedVisitorData?.takeIf { it.isNotBlank() } else null
        val response = getHttpClient().post(url) {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, "https://music.youtube.com")
            header(HttpHeaders.Referrer, "https://music.youtube.com/")
            header(HttpHeaders.UserAgent, WEB_USER_AGENT)
            header("X-YouTube-Client-Name", WEB_REMIX_CLIENT_NUMBER)
            header("X-YouTube-Client-Version", WEB_REMIX_CLIENT_VERSION)
            if (visitorData != null) {
                header("X-Goog-Visitor-Id", visitorData)
            }
            setBody(payload.toString())
        }
        val bodyText = response.bodyAsText()
        if (!response.status.isSuccess()) {
            val detail = YouTubeMusicResponseParser.extractHttpErrorDetail(bodyText)
            val suffix = if (detail != null) " ($detail)" else ""
            throw Exception("YouTube Music вернул HTTP ${response.status.value}$suffix")
        }
        return bodyText
    }

    private fun buildSearchPayload(query: String, params: String? = null): JsonObject = buildJsonObject {
        putJsonObject("context") {
            putJsonObject("client") {
                put("clientName", "WEB_REMIX")
                put("clientVersion", WEB_REMIX_CLIENT_VERSION)
                put("hl", "ru")
                put("gl", "US")
                cachedVisitorData?.takeIf { it.isNotBlank() }?.let { put("visitorData", it) }
            }
        }
        put("query", query)
        if (!params.isNullOrBlank()) {
            put("params", params)
        }
    }

    private fun buildBrowsePayload(browseId: String): JsonObject = buildJsonObject {
        putJsonObject("context") {
            putJsonObject("client") {
                put("clientName", "WEB_REMIX")
                put("clientVersion", WEB_REMIX_CLIENT_VERSION)
                put("hl", "ru")
                put("gl", "US")
                cachedVisitorData?.takeIf { it.isNotBlank() }?.let { put("visitorData", it) }
            }
        }
        put("browseId", browseId)
    }

    private fun buildNextPayload(videoId: String, includeVisitorData: Boolean = false): JsonObject = buildJsonObject {
        putJsonObject("context") {
            putJsonObject("client") {
                put("clientName", "WEB_REMIX")
                put("clientVersion", WEB_REMIX_CLIENT_VERSION)
                put("hl", "en")
                put("gl", "US")
                if (includeVisitorData) {
                    cachedVisitorData?.takeIf { it.isNotBlank() }?.let { put("visitorData", it) }
                }
            }
        }
        put("videoId", videoId)
        put("playlistId", "RDAMVM$videoId")
        put("isAudioOnly", true)
    }

    private fun updateVisitorData(visitorData: String) {
        cachedVisitorData = visitorData
    }

    private fun TrackInfo.toFullTrackInfoWithAlbums(): FullTrackInfo =
        toFullTrackInfo().copy(albums = albums)

    private fun <K, V> putBounded(map: LinkedHashMap<K, V>, key: K, value: V, maxSize: Int) {
        if (map.size >= maxSize && !map.containsKey(key)) {
            val oldest = map.keys.firstOrNull()
            if (oldest != null) map.remove(oldest)
        }
        map[key] = value
    }

    companion object {
        private const val TAG = "YouTubeMusicClient"
        private const val MAX_CACHED_STREAMS = 24
        private const val SEARCH_URL = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false"
        private const val BROWSE_URL = "https://music.youtube.com/youtubei/v1/browse?prettyPrint=false"
        private const val NEXT_URL = "https://music.youtube.com/youtubei/v1/next?prettyPrint=false"
        private const val WEB_REMIX_CLIENT_NUMBER = "67"
        private const val WEB_REMIX_CLIENT_VERSION = "1.20260708.01.00"
        private const val RADIO_SORRY_RETRY_DELAY_MS = 500L
        private const val SONGS_FILTER_PARAMS = "EgWKAQIIAWoQEAUQCRADEAQQChAVEBAQEQ%3D%3D"
        private const val SEARCH_ARTISTS_PARAMS = "EgWKAQIgAWoKEAkQChADEAUQBA%3D%3D"
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

        fun parseDurationMs(text: String): Long = YouTubeMusicResponseParser.parseDurationMs(text)

        internal fun upscaleThumbnailUrl(url: String): String = YouTubeMusicResponseParser.upscaleThumbnailUrl(url)

        fun appendRangeQuery(url: String, startByte: Long, endByte: Long): String {
            val cleaned = url.replace(Regex("""([?&])range=[^&]*&?"""), "$1").trimEnd('&', '?')
            val sep = if ('?' in cleaned) '&' else '?'
            return "$cleaned${sep}range=$startByte-$endByte"
        }
    }
}
