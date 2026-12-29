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
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class YouTubeMusicClient(
    private val getHttpClient: () -> HttpClient,
    private val getProxySettings: () -> ProxySettings = { ProxySettings() },
    private val onRotatePlaybackConnection: () -> Unit = {},
) {
    internal enum class RadioClientKind(val label: String) {
        WEB_REMIX("WEB_REMIX"),
    }

    @kotlin.concurrent.Volatile
    private var cachedVisitorData: String? = null

    private val streamResolver = YouTubeStreamResolver(
        getHttpClient = getHttpClient,
        getProxySettings = getProxySettings,
        getVisitorData = { cachedVisitorData },
        onClearVisitorData = { cachedVisitorData = null },
        notifyProxyPoolRotate = ::notifyProxyPoolRotate,
        onRotatePlaybackConnection = onRotatePlaybackConnection,
    )

    fun onProxyChanged() = streamResolver.onProxyChanged()

    fun userAgentForUrl(url: String): String = streamResolver.userAgentForUrl(url)

    fun readHlsRange(hlsUrl: String, startByte: Long, endByte: Long): ByteArray =
        streamResolver.readHlsRange(hlsUrl, startByte, endByte)

    fun resolveCurrentUrl(originalUrl: String): String = streamResolver.resolveCurrentUrl(originalUrl)

    suspend fun refreshStreamUrl(
        failedUrl: String,
        failedOffset: Long = 0L,
        allowFullReset: Boolean = false,
        onFullReset: () -> Unit = {},
    ): String? = streamResolver.refreshStreamUrl(
        failedUrl = failedUrl,
        failedOffset = failedOffset,
        allowFullReset = allowFullReset,
        onFullReset = onFullReset,
    )

    suspend fun getTrackStreamMeta(
        videoId: String,
        excludeProfiles: Set<String> = emptySet(),
        minProbeOffset: Long = 0L,
    ): TrackStreamMeta = streamResolver.getTrackStreamMeta(
        videoId = videoId,
        excludeProfiles = excludeProfiles,
        minProbeOffset = minProbeOffset,
    )

    suspend fun downloadTrackAudio(videoId: String): DownloadedTrackAudio =
        streamResolver.downloadTrackAudio(videoId)

    internal fun currentRadioClientOrder(): List<RadioClientKind> = listOf(RadioClientKind.WEB_REMIX)

    suspend fun getRadioTracks(videoId: String, limit: Int = 25): List<FullTrackInfo> {
        val cleanVideoId = videoId.removePrefix("yt:").substringBefore(":").trim()
        if (cleanVideoId.isEmpty()) return emptyList()
        streamResolver.applyPendingResetIfNeeded()

        val errors = mutableListOf<Pair<String, String>>()

        when (val result = tryWebRemixRadioEndpoint(cleanVideoId, limit)) {
            is RadioAttemptResult.Success -> {
                CoreLogger.d(
                    "YouTubeMusicClient",
                    "YouTube Radio (WEB_REMIX) OK для $cleanVideoId: ${result.tracks.size} треков (${result.bodyLength} байт)",
                )
                return result.tracks
            }
            is RadioAttemptResult.Failure -> {
                errors.add(RadioClientKind.WEB_REMIX.label to result.message)
                val isRateOrBlock = "403" in result.message || "429" in result.message
                if (isRateOrBlock) {
                    notifyProxyPoolRotate(getHttpClient(), "api")
                    onRotatePlaybackConnection()
                    delay(RADIO_SORRY_RETRY_DELAY_MS)
                    when (val retryResult = tryWebRemixRadioEndpoint(cleanVideoId, limit)) {
                        is RadioAttemptResult.Success -> {
                            CoreLogger.i(
                                "YouTubeMusicClient",
                                "YouTube Radio (WEB_REMIX) OK после повтора для $cleanVideoId: ${retryResult.tracks.size} треков (${retryResult.bodyLength} байт)",
                            )
                            return retryResult.tracks
                        }
                        is RadioAttemptResult.Failure -> {
                            errors.add("${RadioClientKind.WEB_REMIX.label}#retry" to retryResult.message)
                            if ("403" in retryResult.message || "429" in retryResult.message) {
                                notifyProxyPoolRotate(getHttpClient(), "api")
                                onRotatePlaybackConnection()
                            }
                        }
                    }
                }
            }
        }

        val summary = errors.joinToString("; ") { "${it.first}: ${it.second}" }
        throw Exception(summary)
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
        val bodyText = executeYouTubeMusicPost(SEARCH_URL, buildSearchPayload(trimmed))
        return parseSearchResponse(bodyText, limit)
    }

    suspend fun searchCatalog(query: String, limit: Int = 35): SearchResults {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return SearchResults(query = query, items = emptyList())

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
        val browseId = extractYouTubeBrowseId(browseUuidOrId) ?: browseUuidOrId.removePrefix("yt:")
        if (browseId.isBlank()) return emptyList<String>() to emptyList()

        val bodyText = executeYouTubeMusicPost(BROWSE_URL, buildBrowsePayload(browseId))
        val tracks = parseBrowseTracks(bodyText).map { it.toFullTrackInfoWithAlbums() }
        return tracks.map { it.id } to tracks
    }

    fun parseBrowseTracks(rawJson: String): List<TrackInfo> =
        YouTubeMusicResponseParser.parseBrowseTracks(rawJson, ::updateVisitorData)

    suspend fun probeReachable(timeoutMs: Long = 3_000L): Boolean {
        return try {
            val result = withTimeoutOrNull(timeoutMs) {
                val response = getHttpClient().get("https://music.youtube.com/generate_204") {
                    header(HttpHeaders.UserAgent, WEB_USER_AGENT)
                }
                val ok = response.status.value in 200..399
                if (!ok) {
                    CoreLogger.w("YouTubeMusicClient", "probeReachable: HTTP ${response.status.value}")
                }
                ok
            }
            if (result == null) {
                CoreLogger.w("YouTubeMusicClient", "probeReachable: таймаут ${timeoutMs}мс")
            }
            result == true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            CoreLogger.w("YouTubeMusicClient", "probeReachable: ошибка ${t::class.simpleName}: ${t.message}")
            false
        }
    }

    suspend fun resolveArtistBrowseId(artistName: String): String? {
        val clean = artistName.trim()
        if (clean.isBlank()) return null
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
                origin = "https://music.youtube.com",
                clientNumber = WEB_REMIX_CLIENT_NUMBER,
                clientVersion = WEB_REMIX_CLIENT_VERSION,
                userAgent = WEB_USER_AGENT,
                includeReferer = true,
                includeVisitorData = false,
            )
            val tracks = parseRadioResponse(bodyText, seedVideoId = cleanVideoId, limit = limit)
            if (tracks.isNotEmpty()) {
                RadioAttemptResult.Success(tracks = tracks, bodyLength = bodyText.length)
            } else {
                // Пустой HTTP 200 на /next часто означает смену/флаг сессии — сбрасываем visitorData.
                cachedVisitorData = null
                val keysPreview = YouTubeMusicResponseParser.extractTopLevelKeysPreview(bodyText)
                val msg = "HTTP 200 (0 треков, ${bodyText.length} байт, keys=[$keysPreview])"
                CoreLogger.w(
                    "YouTubeMusicClient",
                    "YouTube Radio (WEB_REMIX) вернул пустой ответ для $cleanVideoId: $msg",
                )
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
        origin: String = "https://music.youtube.com",
        clientNumber: String = WEB_REMIX_CLIENT_NUMBER,
        clientVersion: String = WEB_REMIX_CLIENT_VERSION,
        userAgent: String = WEB_USER_AGENT,
        includeReferer: Boolean = true,
        includeVisitorData: Boolean = true,
    ): String {
        val visitorData = if (includeVisitorData) cachedVisitorData?.takeIf { it.isNotBlank() } else null
        val response = getHttpClient().post(url) {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, origin)
            if (includeReferer) {
                header(HttpHeaders.Referrer, "$origin/")
            }
            header(HttpHeaders.UserAgent, userAgent)
            header("X-YouTube-Client-Name", clientNumber)
            header("X-YouTube-Client-Version", clientVersion)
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

    private suspend fun notifyProxyPoolRotate(httpClient: HttpClient, path: String): Boolean {
        if (!getProxySettings().isConfigured) return false
        return try {
            val resp = withTimeoutOrNull(1_000L) {
                httpClient.get("http://rotate.proxy-pool.local/$path")
            }
            resp?.status?.value == 200
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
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
                // Keep radio hl=en so YouTube Music doesn't backfill obscure seeds with regional CIS charts.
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

    companion object {
        private const val SEARCH_URL = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false"
        private const val BROWSE_URL = "https://music.youtube.com/youtubei/v1/browse?prettyPrint=false"
        private const val NEXT_URL = "https://music.youtube.com/youtubei/v1/next?prettyPrint=false"
        private const val WEB_REMIX_CLIENT_NUMBER = "67"
        private const val WEB_REMIX_CLIENT_VERSION = "1.20260708.01.00"
        private const val RADIO_SORRY_RETRY_DELAY_MS = 500L
        private const val SONGS_FILTER_PARAMS = "EgWKAQIIAWoQEAUQCRADEAQQChAVEBAQEQ%3D%3D"
        private const val SEARCH_ARTISTS_PARAMS = "EgWKAQIgAWoKEAkQChADEAUQBA%3D%3D"
        const val HLS_URL_PREFIX = "yt-hls:"
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

        fun parseDurationMs(text: String): Long = YouTubeMusicResponseParser.parseDurationMs(text)

        internal fun upscaleThumbnailUrl(url: String): String = YouTubeMusicResponseParser.upscaleThumbnailUrl(url)

        // googlevideo.com reliably honors &range=start-end in query params, whereas HTTP Range headers often get ignored or throttled.
        fun appendRangeQuery(url: String, startByte: Long, endByte: Long): String {
            val cleaned = url.replace(Regex("""([?&])range=[^&]*&?"""), "$1").trimEnd('&', '?')
            val sep = if ('?' in cleaned) '&' else '?'
            return "$cleaned${sep}range=$startByte-$endByte"
        }
    }
}
