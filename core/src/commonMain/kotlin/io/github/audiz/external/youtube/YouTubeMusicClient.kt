package io.github.audiz.external.youtube

import io.github.audiz.core.CoreLogger
import io.github.audiz.external.makeYouTubeTrackId
import io.github.audiz.models.DownloadedTrackAudio
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.TrackArtistInfo
import io.github.audiz.models.TrackInfo
import io.github.audiz.models.TrackStreamMeta
import io.github.audiz.network.ProxySettings
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*

class YouTubeMusicClient(
    private val getHttpClient: () -> HttpClient,
    private val getProxySettings: () -> ProxySettings = { ProxySettings() },
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val poTokenClient = PoTokenClient()

    private data class PlayerClientProfile(
        val name: String,
        val clientId: String,
        val version: String,
        val userAgent: String,
        val deviceMake: String? = null,
        val deviceModel: String? = null,
        val osName: String? = null,
        val osVersion: String? = null,
        val androidSdkVersion: Int? = null,
        val embedUrl: String? = null,
    )

    private data class CachedHlsAudio(
        val bytes: ByteArray,
        val codec: String,
        val bitrate: Int,
    )

    private var cachedVisitorData: String? = null
    private val stateMutex = Mutex()
    private val urlUserAgents = mutableMapOf<String, String>()
    private val urlToVideoId = mutableMapOf<String, String>()
    private val urlToProfileKey = mutableMapOf<String, String>()
    private val activeUrlByVideoId = mutableMapOf<String, String>()
    private val deprioritizedProfiles = mutableSetOf<String>()
    private val hlsAudioCache = LinkedHashMap<String, CachedHlsAudio>()

    fun userAgentForUrl(url: String): String = urlUserAgents[url] ?: CDN_USER_AGENT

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
            val failedProfile = urlToProfileKey[failedUrl]
            if (failedProfile != null) {
                deprioritizedProfiles.add(failedProfile)
            }
            val exclude = failedProfile?.let(::setOf) ?: emptySet()
            val meta = runCatching { getTrackStreamMeta(videoId, excludeProfiles = exclude) }.getOrNull()
                ?: runCatching { getTrackStreamMeta(videoId) }.getOrNull()
                ?: return@withLock null
            meta.directUrl
        }
    }

    private fun PlayerClientProfile.key(): String = "$name/$version"

    private val playerProfiles = listOf(
        PlayerClientProfile(
            name = "IOS",
            clientId = "5",
            version = "20.10.4",
            userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            deviceMake = "Apple",
            deviceModel = "iPhone16,2",
            osName = "iPhone",
            osVersion = "18.3.2.22D82",
        ),
        PlayerClientProfile(
            name = "TVHTML5",
            clientId = "7",
            version = "7.20250923.13.00",
            userAgent = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version",
        ),
        PlayerClientProfile(
            name = "ANDROID_VR",
            clientId = "28",
            version = "1.65.10",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            osName = "Android",
            osVersion = "12L",
            androidSdkVersion = 32,
        ),
    )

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

        val proxySettings = getProxySettings()
        val potProviderUrl = proxySettings.poTokenProviderUrl
        val poTokenResult = if (potProviderUrl.isNotBlank()) {
            poTokenClient.getPoToken(potProviderUrl, cachedVisitorData)
        } else {
            null
        }

        if (poTokenResult == null && excludeProfiles.isEmpty() && PlatformYouTubeExtractor.isAvailable()) {
            PlatformYouTubeExtractor.downloadAudio(videoId, proxySettings)?.let { downloaded ->
                val cached = CachedHlsAudio(
                    bytes = downloaded.result,
                    codec = downloaded.type,
                    bitrate = downloaded.bitrate ?: 128,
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
        }

        var lastError: String? = null
        val visitorData = poTokenResult?.contentBinding?.takeIf { it.isNotBlank() } ?: cachedVisitorData
        val orderedProfiles = playerProfiles
            .filterNot { it.key() in excludeProfiles }
            .sortedBy { if (it.key() in deprioritizedProfiles) 1 else 0 }

        for (profile in orderedProfiles) {
            try {
                val payload = buildJsonObject {
                    putJsonObject("context") {
                        putJsonObject("client") {
                            put("clientName", profile.name)
                            put("clientVersion", profile.version)
                            put("hl", "ru")
                            put("gl", "US")
                            visitorData?.let { put("visitorData", it) }
                            profile.deviceMake?.let { put("deviceMake", it) }
                            profile.deviceModel?.let { put("deviceModel", it) }
                            profile.osName?.let { put("osName", it) }
                            profile.osVersion?.let { put("osVersion", it) }
                            profile.androidSdkVersion?.let { put("androidSdkVersion", it) }
                        }
                        profile.embedUrl?.let { embed ->
                            putJsonObject("thirdParty") {
                                put("embedUrl", embed)
                            }
                        }
                    }
                    poTokenResult?.poToken?.let { token ->
                        putJsonObject("serviceIntegrityDimensions") {
                            put("poToken", token)
                        }
                    }
                    put("videoId", videoId)
                    put("contentCheckOk", true)
                    put("racyCheckOk", true)
                }

                val response = getHttpClient().post(PLAYER_URL) {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.UserAgent, profile.userAgent)
                    header("X-YouTube-Client-Name", profile.clientId)
                    header("X-YouTube-Client-Version", profile.version)
                    visitorData?.let { header("X-Goog-Visitor-Id", it) }
                    setBody(payload.toString())
                }

                if (!response.status.isSuccess()) {
                    lastError = "${profile.name}/${profile.version}: HTTP ${response.status.value}"
                    CoreLogger.w("YouTubeMusicClient", "Профиль $lastError для $videoId")
                    continue
                }

                val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
                root["responseContext"]?.jsonObject
                    ?.get("visitorData")?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?.let { cachedVisitorData = it }

                val status = root["playabilityStatus"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull
                if (status != null && status != "OK") {
                    val reason = root["playabilityStatus"]?.jsonObject?.get("reason")?.jsonPrimitive?.contentOrNull
                    lastError = "${profile.name}/${profile.version}: $status${reason?.let { " ($it)" }.orEmpty()}"
                    CoreLogger.w("YouTubeMusicClient", "Профиль отклонён ($lastError) для $videoId")
                    continue
                }

                val streamingData = root["streamingData"]?.jsonObject
                val hlsManifestUrl = streamingData?.get("hlsManifestUrl")?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }

                if (hlsManifestUrl != null) {
                    try {
                        val hlsAudio = downloadHlsAudio(hlsManifestUrl, profile.userAgent)
                        if (hlsAudioCache.size >= 4) {
                            val oldestKey = hlsAudioCache.keys.firstOrNull()
                            if (oldestKey != null) hlsAudioCache.remove(oldestKey)
                        }
                        hlsAudioCache[videoId] = hlsAudio
                        CoreLogger.i(
                            "YouTubeMusicClient",
                            "Получен HLS поток для $videoId через ${profile.name}/${profile.version}: codec=${hlsAudio.codec}, bitrate=${hlsAudio.bitrate}kbps, size=${hlsAudio.bytes.size}"
                        )
                        return TrackStreamMeta(
                            directUrl = "$HLS_URL_PREFIX$videoId",
                            aesKey = ByteArray(0),
                            codec = hlsAudio.codec,
                            bitrate = hlsAudio.bitrate,
                            totalSizeBytes = hlsAudio.bytes.size.toLong(),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        CoreLogger.w("YouTubeMusicClient", "HLS поток (${profile.name}) для $videoId не сработал: ${e.message}")
                    }
                }

                val formats = streamingData?.get("adaptiveFormats")?.jsonArray
                if (formats == null) {
                    lastError = "${profile.name}/${profile.version}: нет adaptiveFormats"
                    CoreLogger.w("YouTubeMusicClient", "Профиль без adaptiveFormats ($lastError) для $videoId")
                    continue
                }
                val selected = selectBestAudioFormat(formats)
                if (selected == null) {
                    lastError = "${profile.name}/${profile.version}: нет прямых аудиопотоков"
                    CoreLogger.w("YouTubeMusicClient", "Профиль без прямого url ($lastError) для $videoId")
                    continue
                }

                val streamUrl = poTokenResult?.poToken?.let { token ->
                    val sep = if ('?' in selected.url) '&' else '?'
                    "${selected.url}${sep}pot=$token"
                } ?: selected.url

                val totalSize = selected.contentLength.takeIf { it > 0L }
                    ?: probeContentLength(streamUrl, profile.userAgent)

                if (totalSize <= 0L) {
                    lastError = "${profile.name}/${profile.version}: неизвестный размер аудиопотока"
                    CoreLogger.w("YouTubeMusicClient", "Профиль ($lastError) для $videoId")
                    continue
                }

                if (urlUserAgents.size >= 64) {
                    urlUserAgents.clear()
                    urlToVideoId.clear()
                    urlToProfileKey.clear()
                }
                urlUserAgents[streamUrl] = profile.userAgent
                urlToVideoId[streamUrl] = videoId
                urlToProfileKey[streamUrl] = profile.key()
                activeUrlByVideoId[videoId] = streamUrl

                CoreLogger.i(
                    "YouTubeMusicClient",
                    "Получен поток для $videoId через ${profile.name}/${profile.version}: codec=${selected.codec}, bitrate=${selected.bitrateKbps}kbps, size=$totalSize, pot=${poTokenResult != null}"
                )
                return TrackStreamMeta(
                    directUrl = streamUrl,
                    aesKey = ByteArray(0),
                    codec = selected.codec,
                    bitrate = selected.bitrateKbps,
                    totalSizeBytes = totalSize,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = "${profile.name}/${profile.version}: ${e.message}"
                CoreLogger.w("YouTubeMusicClient", "Ошибка player API (${profile.name}) для $videoId: ${e.message}")
            }
        }

        throw Exception("Не удалось получить аудиопоток YouTube Music${lastError?.let { ": $it" }.orEmpty()}")
    }

    private data class SelectedAudioFormat(
        val url: String,
        val codec: String,
        val bitrateKbps: Int?,
        val contentLength: Long,
        val isMp4: Boolean,
    )

    private fun selectBestAudioFormat(formats: JsonArray): SelectedAudioFormat? {
        val candidates = formats.mapNotNull { elem ->
            val obj = elem.jsonObject
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val mimeType = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (!mimeType.startsWith("audio/", ignoreCase = true)) return@mapNotNull null

            val isMp4 = mimeType.startsWith("audio/mp4", ignoreCase = true)
            val bitrateBps = obj["bitrate"]?.jsonPrimitive?.longOrNull
                ?: obj["averageBitrate"]?.jsonPrimitive?.longOrNull
                ?: 0L
            val bitrateKbps = (bitrateBps / 1000L).toInt().takeIf { it > 0 }
            val contentLength = obj["contentLength"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L

            SelectedAudioFormat(
                url = url,
                codec = if (isMp4) "aac" else "opus",
                bitrateKbps = bitrateKbps,
                contentLength = contentLength,
                isMp4 = isMp4,
            )
        }
        if (candidates.isEmpty()) return null

        // Prefer M4A/AAC because JavaFX (Desktop) and AVPlayer (iOS) play it natively without Opus transcoding.
        val mp4Candidates = candidates.filter { it.isMp4 }
        return (if (mp4Candidates.isNotEmpty()) mp4Candidates else candidates)
            .maxByOrNull { it.bitrateKbps ?: 0 }
    }

    private suspend fun probeContentLength(url: String, userAgent: String): Long {
        val response = getHttpClient().get(url) {
            header(HttpHeaders.Range, "bytes=0-0")
            header(HttpHeaders.UserAgent, userAgent)
        }
        val contentRange = response.headers[HttpHeaders.ContentRange]
        if (contentRange != null && contentRange.contains('/')) {
            val total = contentRange.substringAfter('/').trim().toLongOrNull()
            if (total != null && total > 0L) return total
        }
        return response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L
    }

    suspend fun downloadTrackAudio(videoId: String): DownloadedTrackAudio {
        var meta = getTrackStreamMeta(videoId)
        if (meta.directUrl.startsWith(HLS_URL_PREFIX)) {
            val cached = hlsAudioCache[videoId]
                ?: throw Exception("HLS-поток YouTube недоступен в кэше")
            return DownloadedTrackAudio(result = cached.bytes, type = cached.codec, bitrate = cached.bitrate)
        }
        var total = meta.totalSizeBytes
        var output = ByteArray(total.toInt())
        var offset = 0L
        var currentUrl = meta.directUrl
        var formatSwitches = 0

        while (offset < total) {
            val end = minOf(offset + DOWNLOAD_CHUNK_BYTES - 1L, total - 1L)
            val expectedLen = (end - offset + 1L).toInt()
            var chunk: ByteArray? = null
            var restarted = false

            for (attempt in 1..2) {
                val chunkUrl = appendRangeQuery(currentUrl, offset, end)
                val response = getHttpClient().get(chunkUrl) {
                    header(HttpHeaders.UserAgent, userAgentForUrl(currentUrl))
                }
                if (response.status.isSuccess()) {
                    chunk = response.bodyAsBytes()
                    break
                }
                if (response.status == HttpStatusCode.Forbidden && attempt == 1) {
                    val failedProfile = urlToProfileKey[currentUrl]
                    val exclude = failedProfile?.let(::setOf) ?: emptySet()
                    val newMeta = runCatching { getTrackStreamMeta(videoId, excludeProfiles = exclude) }.getOrNull()
                    if (newMeta != null) {
                        if (newMeta.totalSizeBytes != total && formatSwitches < 2) {
                            meta = newMeta
                            total = newMeta.totalSizeBytes
                            output = ByteArray(total.toInt())
                            offset = 0L
                            currentUrl = newMeta.directUrl
                            formatSwitches++
                            restarted = true
                            break
                        }
                        currentUrl = newMeta.directUrl
                        continue
                    }
                }
                throw Exception("Ошибка загрузки чанка YouTube: HTTP ${response.status.value}")
            }
            if (restarted) continue

            val bytes = chunk ?: break
            if (bytes.isEmpty()) break
            if (bytes.size != expectedLen && offset + bytes.size < total) {
                CoreLogger.w(
                    "YouTubeMusicClient",
                    "Неожиданный размер чанка для $videoId на offset=$offset: получено ${bytes.size}, ожидалось $expectedLen"
                )
            }
            val copyLen = minOf(bytes.size, (total - offset).toInt())
            bytes.copyInto(output, destinationOffset = offset.toInt(), startIndex = 0, endIndex = copyLen)
            offset += copyLen
        }

        if (offset < total) {
            throw Exception("Загружено $offset из $total байт аудиопотока YouTube")
        }

        CoreLogger.i("YouTubeMusicClient", "Трек $videoId полностью загружен ($total байт, codec=${meta.codec})")
        return DownloadedTrackAudio(
            result = output,
            type = meta.codec,
            bitrate = meta.bitrate,
        )
    }

    private suspend fun downloadHlsAudio(masterManifestUrl: String, userAgent: String): CachedHlsAudio {
        val masterResponse = getHttpClient().get(masterManifestUrl) {
            header(HttpHeaders.UserAgent, userAgent)
        }
        if (!masterResponse.status.isSuccess()) {
            throw Exception("HLS master HTTP ${masterResponse.status.value}")
        }
        val masterText = masterResponse.bodyAsText()
        val audioMediaUrl = selectAudioPlaylistFromMaster(masterText)
            ?: throw Exception("В HLS манифесте не найдена аудиодорожка")

        val mediaResponse = getHttpClient().get(audioMediaUrl) {
            header(HttpHeaders.UserAgent, userAgent)
        }
        if (!mediaResponse.status.isSuccess()) {
            throw Exception("HLS media HTTP ${mediaResponse.status.value}")
        }
        val mediaText = mediaResponse.bodyAsText()

        val initUrl = EXT_X_MAP_URI_REGEX.find(mediaText)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
        val segmentUrls = mediaText
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (segmentUrls.isEmpty()) {
            throw Exception("Пустой HLS аудиоплейлист")
        }

        val allUrls = if (initUrl != null) listOf(initUrl) + segmentUrls else segmentUrls
        val semaphore = Semaphore(6)
        val chunks = coroutineScope {
            allUrls.map { segUrl ->
                async {
                    semaphore.withPermit {
                        val segResponse = getHttpClient().get(segUrl) {
                            header(HttpHeaders.UserAgent, userAgent)
                        }
                        if (!segResponse.status.isSuccess()) {
                            throw Exception("HLS сегмент HTTP ${segResponse.status.value}")
                        }
                        segResponse.bodyAsBytes()
                    }
                }
            }.awaitAll()
        }

        val totalBytes = chunks.sumOf { it.size }
        val result = ByteArray(totalBytes)
        var pos = 0
        for (chunk in chunks) {
            chunk.copyInto(result, destinationOffset = pos)
            pos += chunk.size
        }

        return CachedHlsAudio(
            bytes = result,
            codec = "aac",
            bitrate = 128,
        )
    }

    internal fun selectAudioPlaylistFromMaster(masterText: String): String? {
        val audioLines = masterText.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("#EXT-X-MEDIA:") && "TYPE=AUDIO" in it }
            .toList()

        // Prefer highest-quality stereo AAC group (YouTube typically lists 234/140 high-bitrate last or marked DEFAULT=YES).
        val preferred = audioLines
            .filterNot { "CHANNELS=\"6\"" in it }
            .ifEmpty { audioLines }
            .sortedByDescending { line ->
                when {
                    "GROUP-ID=\"234\"" in line || "GROUP-ID=\"141\"" in line -> 3
                    "GROUP-ID=\"140\"" in line || "DEFAULT=YES" in line -> 2
                    else -> 1
                }
            }
            .firstOrNull()

        return preferred?.let { line ->
            HLS_URI_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
        }
    }

    companion object {
        private const val SEARCH_URL = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false"
        private const val PLAYER_URL = "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false"
        const val HLS_URL_PREFIX = "yt-hls:"
        private const val ONE_MEGABYTE = 1024L * 1024L
        private const val DOWNLOAD_CHUNK_BYTES = 1024 * 1024L
        private val HLS_URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")
        private val EXT_X_MAP_URI_REGEX = Regex("""#EXT-X-MAP:[^\n]*URI="([^"]+)"""")
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
        internal const val CDN_USER_AGENT =
            "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"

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
