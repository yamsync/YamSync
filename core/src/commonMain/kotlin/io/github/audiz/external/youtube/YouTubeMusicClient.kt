package io.github.audiz.external.youtube

import io.github.audiz.core.CoreLogger
import io.github.audiz.external.makeYouTubeTrackId
import io.github.audiz.models.DownloadedTrackAudio
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.TrackArtistInfo
import io.github.audiz.models.TrackInfo
import io.github.audiz.models.TrackStreamMeta
import io.github.audiz.network.ProxySettings
import io.github.youtubeextractor.api.AudioCodec
import io.github.youtubeextractor.api.AudioStream
import io.github.youtubeextractor.api.PoToken
import io.github.youtubeextractor.api.PoTokenProvider
import io.github.youtubeextractor.api.StreamProtocol
import io.github.youtubeextractor.api.YouTubeExtractor
import io.github.youtubeextractor.api.YouTubeExtractorConfig
import io.github.youtubeextractor.api.YouTubeLogger
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

class YouTubeMusicClient(
    private val getHttpClient: () -> HttpClient,
    private val getProxySettings: () -> ProxySettings = { ProxySettings() },
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val poTokenClient = PoTokenClient()

    private val extractor: YouTubeExtractor by lazy {
        YouTubeExtractor.create(
            YouTubeExtractorConfig(
                language = "ru",
                country = "US",
                httpClientProvider = getHttpClient,
                poTokenProvider = PoTokenProvider { request ->
                    val providerUrl = getProxySettings().poTokenProviderUrl
                    if (providerUrl.isBlank()) return@PoTokenProvider null
                    val res = poTokenClient.getPoToken(
                        providerBaseUrl = providerUrl,
                        contentBinding = request.visitorData ?: cachedVisitorData,
                    ) ?: return@PoTokenProvider null
                    PoToken(value = res.poToken, contentBinding = res.contentBinding)
                },
                logger = YouTubeLogger { level, tag, message ->
                    when (level) {
                        YouTubeLogger.Level.DEBUG -> Unit
                        YouTubeLogger.Level.INFO -> CoreLogger.i(tag, message)
                        YouTubeLogger.Level.WARN -> CoreLogger.w(tag, message)
                        YouTubeLogger.Level.ERROR -> CoreLogger.e(tag, message)
                    }
                },
            )
        )
    }

    private data class CachedHlsAudio(
        val bytes: ByteArray,
        val codec: String,
        val bitrate: Int,
    )

    private var cachedVisitorData: String? = null
    private val stateMutex = Mutex()
    private val urlUserAgents = mutableMapOf<String, String>()
    private val urlToVideoId = mutableMapOf<String, String>()
    private val urlToClientName = mutableMapOf<String, String>()
    private val activeUrlByVideoId = mutableMapOf<String, String>()
    private val hlsAudioCache = LinkedHashMap<String, CachedHlsAudio>()

    fun userAgentForUrl(url: String): String = urlUserAgents[url] ?: DEFAULT_STREAM_USER_AGENT

    fun readHlsRange(hlsUrl: String, startByte: Long, endByte: Long): ByteArray {
        val videoId = hlsUrl.removePrefix(HLS_URL_PREFIX)
        val data = hlsAudioCache[videoId]?.bytes ?: return ByteArray(0)
        val from = startByte.toInt().coerceIn(0, data.size)
        val to = (endByte + 1L).toInt().coerceIn(from, data.size)
        return if (from < to) data.copyOfRange(from, to) else ByteArray(0)
    }

    fun resolveCurrentUrl(originalUrl: String): String {
        val videoId = urlToVideoId[originalUrl] ?: return originalUrl
        return activeUrlByVideoId[videoId] ?: originalUrl
    }

    suspend fun refreshStreamUrl(failedUrl: String): String? {
        val videoId = urlToVideoId[failedUrl] ?: return null
        return stateMutex.withLock {
            val latest = activeUrlByVideoId[videoId]
            if (latest != null && latest != failedUrl) {
                return@withLock latest
            }
            val failedClient = urlToClientName[failedUrl]
            val exclude = failedClient?.let(::setOf) ?: emptySet()
            val meta = runCatching { getTrackStreamMeta(videoId, excludeProfiles = exclude) }.getOrNull()
                ?: runCatching { getTrackStreamMeta(videoId) }.getOrNull()
                ?: return@withLock null
            meta.directUrl
        }
    }

    suspend fun searchTracks(query: String, limit: Int = 25): List<TrackInfo> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val payload = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "WEB_REMIX")
                    put("clientVersion", "1.20250310.01.00")
                    put("hl", "ru")
                    put("gl", "US")
                }
            }
            put("query", trimmed)
        }

        val response = getHttpClient().post(SEARCH_URL) {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Origin, "https://music.youtube.com")
            header(HttpHeaders.Referrer, "https://music.youtube.com/")
            header(HttpHeaders.UserAgent, WEB_USER_AGENT)
            setBody(payload.toString())
        }

        val bodyText = response.bodyAsText()
        if (!response.status.isSuccess()) {
            throw Exception("YouTube Music вернул HTTP ${response.status.value}")
        }

        return parseSearchResponse(bodyText, limit)
    }

    fun parseSearchResponse(rawJson: String, limit: Int = 25): List<TrackInfo> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        root["responseContext"]?.jsonObject
            ?.get("visitorData")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?.let { cachedVisitorData = it }
        val tabs = root["contents"]?.jsonObject
            ?.get("tabbedSearchResultsRenderer")?.jsonObject
            ?.get("tabs")?.jsonArray
            ?: return emptyList()

        val results = mutableListOf<TrackInfo>()
        val seenVideoIds = HashSet<String>()

        for (tab in tabs) {
            val sectionContents = tab.jsonObject["tabRenderer"]?.jsonObject
                ?.get("content")?.jsonObject
                ?.get("sectionListRenderer")?.jsonObject
                ?.get("contents")?.jsonArray
                ?: continue

            for (section in sectionContents) {
                val obj = section.jsonObject
                obj["musicCardShelfRenderer"]?.jsonObject?.let { card ->
                    parseCardShelfTrack(card)?.let { track ->
                        if (seenVideoIds.add(track.id)) results.add(track)
                    }
                    card["contents"]?.jsonArray?.forEach { nested ->
                        nested.jsonObject["musicResponsiveListItemRenderer"]?.jsonObject?.let { item ->
                            parseResponsiveTrack(item)?.let { track ->
                                if (seenVideoIds.add(track.id)) results.add(track)
                            }
                        }
                    }
                }
                obj["musicShelfRenderer"]?.jsonObject
                    ?.get("contents")?.jsonArray
                    ?.forEach { itemWrapper ->
                        itemWrapper.jsonObject["musicResponsiveListItemRenderer"]?.jsonObject?.let { item ->
                            parseResponsiveTrack(item)?.let { track ->
                                if (seenVideoIds.add(track.id)) results.add(track)
                            }
                        }
                    }
                if (results.size >= limit) break
            }
            if (results.size >= limit) break
        }

        return results.take(limit)
    }

    private fun parseCardShelfTrack(card: JsonObject): TrackInfo? {
        val titleRun = card["title"]?.jsonObject?.get("runs")?.jsonArray?.firstOrNull()?.jsonObject
        val videoId = titleRun
            ?.get("navigationEndpoint")?.jsonObject
            ?.get("watchEndpoint")?.jsonObject
            ?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: card["onTap"]?.jsonObject
                ?.get("watchEndpoint")?.jsonObject
                ?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: return null

        val title = card["title"]?.jsonObject?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        val subtitleRuns = card["subtitle"]?.jsonObject?.get("runs")?.jsonArray
        val meta = extractSubtitleMeta(subtitleRuns)
        val coverUri = extractBestThumbnail(card["thumbnail"]?.jsonObject)

        return TrackInfo(
            id = makeYouTubeTrackId(videoId),
            title = title,
            durationMs = meta.durationMs,
            artists = meta.artists.ifEmpty { listOf(TrackArtistInfo(id = 0L, name = "YouTube Music")) },
            coverUri = coverUri,
            albums = meta.albumTitle?.let { listOf(FullAlbumInfo(id = 0L, title = it)) } ?: emptyList(),
        )
    }

    private fun parseResponsiveTrack(item: JsonObject): TrackInfo? {
        val videoId = item["playlistItemData"]?.jsonObject?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: item["overlay"]?.jsonObject
                ?.get("musicItemThumbnailOverlayRenderer")?.jsonObject
                ?.get("content")?.jsonObject
                ?.get("musicPlayButtonRenderer")?.jsonObject
                ?.get("playNavigationEndpoint")?.jsonObject
                ?.get("watchEndpoint")?.jsonObject
                ?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: return null

        val flexColumns = item["flexColumns"]?.jsonArray ?: return null
        val title = flexColumns.getOrNull(0)?.jsonObject
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
            ?.get("text")?.jsonObject
            ?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        val subtitleRuns = flexColumns.getOrNull(1)?.jsonObject
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
            ?.get("text")?.jsonObject
            ?.get("runs")?.jsonArray

        val meta = extractSubtitleMeta(subtitleRuns)
        val fixedDuration = item["fixedColumns"]?.jsonArray
            ?.firstOrNull()?.jsonObject
            ?.get("musicResponsiveListItemFixedColumnRenderer")?.jsonObject
            ?.get("text")?.jsonObject
            ?.get("runs")?.jsonArray
            ?.firstOrNull()?.jsonObject
            ?.get("text")?.jsonPrimitive?.contentOrNull
            ?.let(::parseDurationMs)
            ?: 0L

        val durationMs = if (meta.durationMs > 0L) meta.durationMs else fixedDuration
        val coverUri = extractBestThumbnail(item["thumbnail"]?.jsonObject)

        return TrackInfo(
            id = makeYouTubeTrackId(videoId),
            title = title,
            durationMs = durationMs,
            artists = meta.artists.ifEmpty { listOf(TrackArtistInfo(id = 0L, name = "YouTube Music")) },
            coverUri = coverUri,
            albums = meta.albumTitle?.let { listOf(FullAlbumInfo(id = 0L, title = it)) } ?: emptyList(),
        )
    }

    private data class SubtitleMeta(
        val artists: List<TrackArtistInfo>,
        val albumTitle: String?,
        val durationMs: Long,
    )

    private fun extractSubtitleMeta(runs: JsonArray?): SubtitleMeta {
        if (runs == null) return SubtitleMeta(emptyList(), null, 0L)

        val artists = mutableListOf<TrackArtistInfo>()
        val fallbackCandidates = mutableListOf<String>()
        var albumTitle: String? = null
        var durationMs = 0L

        for (element in runs) {
            val runObj = element.jsonObject
            val text = runObj["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (text.isEmpty() || text == "•" || text == "&" || text == ",") continue

            val parsedDuration = parseDurationMs(text)
            if (parsedDuration > 0L) {
                durationMs = parsedDuration
                continue
            }

            val browseEndpoint = runObj["navigationEndpoint"]?.jsonObject?.get("browseEndpoint")?.jsonObject
            val pageType = browseEndpoint
                ?.get("browseEndpointContextSupportedData")?.jsonObject
                ?.get("browseEndpointContextMusicConfig")?.jsonObject
                ?.get("pageType")?.jsonPrimitive?.contentOrNull
            val browseId = browseEndpoint?.get("browseId")?.jsonPrimitive?.contentOrNull.orEmpty()

            when {
                pageType == "MUSIC_PAGE_TYPE_ARTIST" ||
                    pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL" ||
                    browseId.startsWith("UC") -> {
                    artists.add(TrackArtistInfo(id = 0L, name = text))
                }
                pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPREb_") -> {
                    if (albumTitle == null) albumTitle = text
                }
                else -> {
                    if (!isMetadataNoise(text)) {
                        fallbackCandidates.add(text)
                    }
                }
            }
        }

        if (artists.isEmpty() && fallbackCandidates.isNotEmpty()) {
            artists.add(TrackArtistInfo(id = 0L, name = fallbackCandidates.first()))
            if (albumTitle == null && fallbackCandidates.size >= 2) {
                albumTitle = fallbackCandidates[1]
            }
        } else if (albumTitle == null && fallbackCandidates.isNotEmpty()) {
            albumTitle = fallbackCandidates.first()
        }

        return SubtitleMeta(artists = artists, albumTitle = albumTitle, durationMs = durationMs)
    }

    private fun isMetadataNoise(text: String): Boolean {
        val lower = text.lowercase()
        if (lower in TYPE_LABELS) return true
        if ("views" in lower || "просмотр" in lower || "plays" in lower || "прослуш" in lower) return true
        if (lower.matches(Regex("""\d{4}"""))) return true
        return false
    }

    private fun extractBestThumbnail(thumbnailObj: JsonObject?): String? {
        val thumbnails = thumbnailObj
            ?.get("musicThumbnailRenderer")?.jsonObject
            ?.get("thumbnail")?.jsonObject
            ?.get("thumbnails")?.jsonArray
            ?: return null

        val bestUrl = thumbnails
            .mapNotNull { it.jsonObject["url"]?.jsonPrimitive?.contentOrNull }
            .lastOrNull()
            ?: return null

        return upscaleThumbnailUrl(bestUrl)
    }

    suspend fun getTrackStreamMeta(
        videoId: String,
        excludeProfiles: Set<String> = emptySet(),
    ): TrackStreamMeta {
        hlsAudioCache[videoId]?.let { cached ->
            return TrackStreamMeta(
                directUrl = "$HLS_URL_PREFIX$videoId",
                aesKey = ByteArray(0),
                codec = cached.codec,
                bitrate = cached.bitrate,
                totalSizeBytes = cached.bytes.size.toLong(),
            )
        }

        val stream = try {
            extractor.resolveBestAudioStream(videoId, excludeClients = excludeProfiles)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw Exception("Не удалось получить аудиопоток YouTube Music: ${e.message}", e)
        }

        if (stream.protocol == StreamProtocol.HLS) {
            val hlsAudio = extractor.downloadStream(stream)
            val cached = CachedHlsAudio(
                bytes = hlsAudio.bytes,
                codec = hlsAudio.codec.toCoreCodec(),
                bitrate = hlsAudio.bitrateKbps ?: 128,
            )
            if (hlsAudioCache.size >= 4) {
                val oldestKey = hlsAudioCache.keys.firstOrNull()
                if (oldestKey != null) hlsAudioCache.remove(oldestKey)
            }
            hlsAudioCache[videoId] = cached
            return TrackStreamMeta(
                directUrl = "$HLS_URL_PREFIX$videoId",
                aesKey = ByteArray(0),
                codec = cached.codec,
                bitrate = cached.bitrate,
                totalSizeBytes = cached.bytes.size.toLong(),
            )
        }

        registerStream(videoId, stream)
        return TrackStreamMeta(
            directUrl = stream.url,
            aesKey = ByteArray(0),
            codec = stream.codec.toCoreCodec(),
            bitrate = stream.bitrateKbps,
            totalSizeBytes = stream.contentLengthBytes,
        )
    }

    suspend fun downloadTrackAudio(videoId: String): DownloadedTrackAudio {
        hlsAudioCache[videoId]?.let { cached ->
            return DownloadedTrackAudio(result = cached.bytes, type = cached.codec, bitrate = cached.bitrate)
        }
        val downloaded = extractor.downloadAudio(videoId)
        return DownloadedTrackAudio(
            result = downloaded.bytes,
            type = downloaded.codec.toCoreCodec(),
            bitrate = downloaded.bitrateKbps,
        )
    }

    private suspend fun registerStream(videoId: String, stream: AudioStream) {
        stateMutex.withLock {
            if (urlUserAgents.size >= 64) {
                urlUserAgents.clear()
                urlToVideoId.clear()
                urlToClientName.clear()
            }
            urlUserAgents[stream.url] = stream.userAgent
            urlToVideoId[stream.url] = videoId
            urlToClientName[stream.url] = stream.clientName
            activeUrlByVideoId[videoId] = stream.url
        }
    }

    private fun AudioCodec.toCoreCodec(): String = when (this) {
        AudioCodec.AAC -> "aac"
        AudioCodec.OPUS -> "opus"
        AudioCodec.MP3 -> "mp3"
        AudioCodec.UNKNOWN -> "aac"
    }

    companion object {
        private const val SEARCH_URL = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false"
        const val HLS_URL_PREFIX = "yt-hls:"
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
        private const val DEFAULT_STREAM_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"

        private val TYPE_LABELS = setOf(
            "song", "track", "video", "music video", "audio", "album", "single", "ep",
            "playlist", "artist", "podcast", "episode",
            "песня", "композиция", "трек", "видео", "клип", "музыкальное видео", "аудио",
            "альбом", "сингл", "плейлист", "исполнитель", "подкаст", "выпуск", "эпизод",
        )

        fun parseDurationMs(text: String): Long {
            val parts = text.trim().split(':')
            if (parts.size !in 2..3) return 0L
            val nums = parts.map { it.toLongOrNull() ?: return 0L }
            val seconds = if (nums.size == 2) {
                nums[0] * 60L + nums[1]
            } else {
                nums[0] * 3600L + nums[1] * 60L + nums[2]
            }
            return seconds * 1000L
        }

        internal fun upscaleThumbnailUrl(url: String): String {
            if ("googleusercontent.com" in url && "=w" in url) {
                return url.replace(Regex("""=w\d+-h\d+[^&]*"""), "=w600-h600-l90-rj")
            }
            return url
        }

        // googlevideo.com reliably honors &range=start-end in query params, whereas HTTP Range headers often get ignored or throttled.
        fun appendRangeQuery(url: String, startByte: Long, endByte: Long): String {
            val cleaned = url.replace(Regex("""([?&])range=[^&]*&?"""), "$1").trimEnd('&', '?')
            val sep = if ('?' in cleaned) '&' else '?'
            return "$cleaned${sep}range=$startByte-$endByte"
        }
    }
}
