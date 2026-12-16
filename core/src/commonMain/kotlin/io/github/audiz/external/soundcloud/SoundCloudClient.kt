package io.github.audiz.external.soundcloud

import io.github.audiz.core.CoreLogger
import io.github.audiz.external.extractSoundCloudTrackId
import io.github.audiz.external.makeSoundCloudTrackId
import io.github.audiz.models.DownloadedTrackAudio
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.TrackArtistInfo
import io.github.audiz.models.TrackInfo
import io.github.audiz.models.TrackStreamMeta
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

class SoundCloudClient(
    private val getHttpClient: () -> HttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val clientIdMutex = Mutex()
    private var cachedClientId: String? = null

    internal data class TranscodingInfo(
        val url: String,
        val protocol: String,
        val mimeType: String,
        val preset: String = "",
        val trackAuthorization: String? = null,
    )

    private data class CachedHlsAudio(
        val bytes: ByteArray,
        val codec: String,
        val bitrate: Int,
    )

    private val transcodingsCache = mutableMapOf<String, List<TranscodingInfo>>()
    private val hlsAudioCache = LinkedHashMap<String, CachedHlsAudio>()

    suspend fun ensureClientId(forceRefresh: Boolean = false): String {
        if (!forceRefresh) {
            cachedClientId?.let { return it }
        }
        return clientIdMutex.withLock {
            if (!forceRefresh) {
                cachedClientId?.let { return@withLock it }
            }
            val fetched = fetchFreshClientId()
            cachedClientId = fetched
            CoreLogger.i("SoundCloudClient", "Получен client_id SoundCloud (${fetched.take(6)}...)")
            fetched
        }
    }

    private suspend fun fetchFreshClientId(): String {
        val homeResponse = getHttpClient().get(HOME_URL) {
            header(HttpHeaders.UserAgent, WEB_USER_AGENT)
        }
        if (!homeResponse.status.isSuccess()) {
            throw Exception("SoundCloud недоступен (HTTP ${homeResponse.status.value})")
        }
        val html = homeResponse.bodyAsText()

        extractClientIdFromText(html)?.let { return it }

        val scriptUrls = SCRIPT_URL_REGEX.findAll(html)
            .map { it.value }
            .toList()
            .reversed()

        for (scriptUrl in scriptUrls.take(6)) {
            try {
                val scriptResponse = getHttpClient().get(scriptUrl) {
                    header(HttpHeaders.UserAgent, WEB_USER_AGENT)
                }
                if (!scriptResponse.status.isSuccess()) continue
                extractClientIdFromText(scriptResponse.bodyAsText())?.let { return it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }

        throw Exception("Не удалось получить client_id SoundCloud")
    }

    suspend fun searchTracks(query: String, limit: Int = 25): List<TrackInfo> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        for (attempt in 1..2) {
            val clientId = ensureClientId(forceRefresh = attempt > 1)
            val response = getHttpClient().get("$API_BASE/search/tracks") {
                header(HttpHeaders.UserAgent, WEB_USER_AGENT)
                parameter("q", trimmed)
                parameter("client_id", clientId)
                parameter("limit", limit)
                parameter("offset", 0)
            }
            if ((response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) && attempt == 1) {
                continue
            }
            if (!response.status.isSuccess()) {
                throw Exception("SoundCloud вернул HTTP ${response.status.value}")
            }
            return parseSearchResponse(response.bodyAsText(), limit)
        }

        throw Exception("Не удалось выполнить поиск в SoundCloud")
    }

    suspend fun getRelatedTracks(
        scTrackId: String,
        limit: Int = 20,
        excludePreviews: Boolean = true,
        minDurationMs: Long = 90_000L,
        maxDurationMs: Long = 600_000L,
    ): List<TrackInfo> {
        val cleanId = extractSoundCloudTrackId(scTrackId) ?: scTrackId.trim()
        if (cleanId.isEmpty()) return emptyList()

        for (attempt in 1..2) {
            val clientId = ensureClientId(forceRefresh = attempt > 1)
            val response = getHttpClient().get("$API_BASE/tracks/$cleanId/related") {
                header(HttpHeaders.UserAgent, WEB_USER_AGENT)
                parameter("client_id", clientId)
                parameter("limit", limit)
                parameter("offset", 0)
            }
            if ((response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) && attempt == 1) {
                continue
            }
            if (!response.status.isSuccess()) {
                throw Exception("SoundCloud related вернул HTTP ${response.status.value}")
            }
            return parseSearchResponse(
                rawJson = response.bodyAsText(),
                limit = limit,
                excludePreviews = excludePreviews,
                minDurationMs = minDurationMs,
                maxDurationMs = maxDurationMs,
            )
        }
        return emptyList()
    }

    fun parseSearchResponse(
        rawJson: String,
        limit: Int = 25,
        excludePreviews: Boolean = false,
        minDurationMs: Long = 0L,
        maxDurationMs: Long = Long.MAX_VALUE,
    ): List<TrackInfo> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val collection = root["collection"]?.jsonArray ?: return emptyList()

        val fullTracks = mutableListOf<TrackInfo>()
        val previewTracks = mutableListOf<TrackInfo>()

        for (elem in collection) {
            val obj = elem.jsonObject
            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val rawTitle = obj["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val artistName = obj["user"]?.jsonObject?.get("username")?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: "SoundCloud"
            val durationMs = obj["duration"]?.jsonPrimitive?.longOrNull ?: 0L
            val fullDurationMs = obj["full_duration"]?.jsonPrimitive?.longOrNull ?: durationMs
            val policy = obj["policy"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val trackAuth = obj["track_authorization"]?.jsonPrimitive?.contentOrNull

            val isPreview = policy.equals("SNIP", ignoreCase = true) ||
                (fullDurationMs > durationMs + 5_000L && durationMs <= 35_000L)
            if (excludePreviews && isPreview) continue
            if (minDurationMs > 0L && durationMs > 0L && durationMs < minDurationMs) continue
            if (maxDurationMs < Long.MAX_VALUE && durationMs > maxDurationMs) continue

            val transcodings = parseTranscodings(obj["media"]?.jsonObject, trackAuth)
            if (selectPreferredTranscoding(transcodings) == null) continue

            if (transcodingsCache.size >= 200) transcodingsCache.clear()
            transcodingsCache[id] = transcodings

            val artworkUrl = (obj["artwork_url"]?.jsonPrimitive?.contentOrNull
                ?: obj["user"]?.jsonObject?.get("avatar_url")?.jsonPrimitive?.contentOrNull)
                ?.let(::upscaleArtworkUrl)

            val genre = obj["genre"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val title = if (isPreview) "$rawTitle (превью)" else rawTitle

            val track = TrackInfo(
                id = makeSoundCloudTrackId(id),
                title = title,
                durationMs = durationMs,
                artists = listOf(TrackArtistInfo(id = 0L, name = artistName)),
                coverUri = artworkUrl,
                albums = genre?.let { listOf(FullAlbumInfo(id = 0L, title = it, genre = it)) } ?: emptyList(),
            )
            if (isPreview) previewTracks.add(track) else fullTracks.add(track)
        }

        return (fullTracks + previewTracks).take(limit)
    }

    private fun parseTranscodings(mediaObj: JsonObject?, trackAuth: String?): List<TranscodingInfo> {
        val arr = mediaObj?.get("transcodings")?.jsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item.jsonObject
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val format = obj["format"]?.jsonObject ?: return@mapNotNull null
            val protocol = format["protocol"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val mimeType = format["mime_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val preset = obj["preset"]?.jsonPrimitive?.contentOrNull.orEmpty()
            TranscodingInfo(
                url = url,
                protocol = protocol,
                mimeType = mimeType,
                preset = preset,
                trackAuthorization = trackAuth,
            )
        }
    }

    private fun orderedTranscodings(transcodings: List<TranscodingInfo>): List<TranscodingInfo> {
        // SoundCloud retired legacy MP3/Opus transcodings in favor of AAC HLS (audio/mp4).
        val aacHls = transcodings
            .filter {
                it.protocol.equals("hls", ignoreCase = true) &&
                    (it.mimeType.contains("mp4", ignoreCase = true) ||
                        it.mimeType.contains("aac", ignoreCase = true) ||
                        it.preset.contains("aac", ignoreCase = true))
            }
            .sortedByDescending { if (it.preset.contains("160")) 2 else if (it.preset.contains("96")) 1 else 0 }

        val progressive = transcodings.filter {
            it.protocol.equals("progressive", ignoreCase = true) &&
                !it.mimeType.contains("opus", ignoreCase = true)
        }

        val mp3Hls = transcodings.filter {
            it.protocol.equals("hls", ignoreCase = true) && it.mimeType.contains("mpeg", ignoreCase = true)
        }

        return (aacHls + progressive + mp3Hls).distinctBy { it.url }
    }

    private fun selectPreferredTranscoding(transcodings: List<TranscodingInfo>): TranscodingInfo? =
        orderedTranscodings(transcodings).firstOrNull()

    suspend fun getTrackStreamMeta(scTrackId: String): TrackStreamMeta {
        val cached = transcodingsCache[scTrackId]
        val attempts = if (cached != null) listOf(cached, null) else listOf(null)
        var lastError: String? = null

        for (preset in attempts) {
            val transcodings = preset ?: fetchTrackTranscodings(scTrackId)
            val candidates = orderedTranscodings(transcodings)
            if (candidates.isEmpty()) {
                lastError = "нет поддерживаемого MP3-потока"
                continue
            }

            for (selected in candidates) {
                try {
                    val resolvedUrl = resolveTranscodingStreamUrl(selected)
                    val isAac = selected.mimeType.contains("mp4", ignoreCase = true) ||
                        selected.mimeType.contains("aac", ignoreCase = true) ||
                        selected.preset.contains("aac", ignoreCase = true)
                    val codec = if (isAac) "aac" else "mp3"
                    val bitrate = when {
                        selected.preset.contains("160") -> 160
                        selected.preset.contains("96") -> 96
                        else -> 128
                    }

                    if (selected.protocol.equals("hls", ignoreCase = true)) {
                        val cachedHls = hlsAudioCache[scTrackId] ?: run {
                            val bytes = downloadHlsStream(resolvedUrl)
                            CachedHlsAudio(bytes = bytes, codec = codec, bitrate = bitrate).also { entry ->
                                if (hlsAudioCache.size >= 4) {
                                    val oldestKey = hlsAudioCache.keys.firstOrNull()
                                    if (oldestKey != null) hlsAudioCache.remove(oldestKey)
                                }
                                hlsAudioCache[scTrackId] = entry
                            }
                        }
                        CoreLogger.i(
                            "SoundCloudClient",
                            "Подготовлен HLS $codec (${cachedHls.bitrate}kbps) для sc:$scTrackId (${cachedHls.bytes.size} байт)"
                        )
                        return TrackStreamMeta(
                            directUrl = "$HLS_URL_PREFIX$scTrackId",
                            aesKey = ByteArray(0),
                            codec = cachedHls.codec,
                            bitrate = cachedHls.bitrate,
                            totalSizeBytes = cachedHls.bytes.size.toLong(),
                        )
                    }

                    val totalSize = probeContentLength(resolvedUrl)
                    if (totalSize <= 0L) {
                        lastError = "не удалось определить размер (${selected.protocol})"
                        continue
                    }

                    CoreLogger.i("SoundCloudClient", "Получен progressive $codec для sc:$scTrackId ($totalSize байт)")
                    return TrackStreamMeta(
                        directUrl = resolvedUrl,
                        aesKey = ByteArray(0),
                        codec = codec,
                        bitrate = bitrate,
                        totalSizeBytes = totalSize,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = "${selected.protocol}/${selected.preset.ifBlank { selected.mimeType }}: ${e.message}"
                    CoreLogger.w("SoundCloudClient", "Transcoding ${selected.protocol} (${selected.preset}) для sc:$scTrackId не сработал: ${e.message}")
                }
            }
        }

        throw Exception("Не удалось получить аудиопоток SoundCloud для sc:$scTrackId${lastError?.let { ": $it" }.orEmpty()}")
    }

    fun readHlsRange(hlsUrl: String, startByte: Long, endByte: Long): ByteArray {
        val scTrackId = hlsUrl.removePrefix(HLS_URL_PREFIX)
        val data = hlsAudioCache[scTrackId]?.bytes ?: return ByteArray(0)
        val from = startByte.toInt().coerceIn(0, data.size)
        val to = (endByte + 1L).toInt().coerceIn(from, data.size)
        return if (from < to) data.copyOfRange(from, to) else ByteArray(0)
    }

    suspend fun downloadTrackAudio(scTrackId: String): DownloadedTrackAudio {
        val meta = getTrackStreamMeta(scTrackId)
        if (meta.directUrl.startsWith(HLS_URL_PREFIX)) {
            val cached = hlsAudioCache[scTrackId]
                ?: throw Exception("HLS-поток SoundCloud недоступен в кэше")
            return DownloadedTrackAudio(result = cached.bytes, type = cached.codec, bitrate = cached.bitrate)
        }

        val total = meta.totalSizeBytes
        val output = ByteArray(total.toInt())
        var offset = 0L

        while (offset < total) {
            val end = minOf(offset + DOWNLOAD_CHUNK_BYTES - 1L, total - 1L)
            val response = getHttpClient().get(meta.directUrl) {
                header(HttpHeaders.Range, "bytes=$offset-$end")
                header(HttpHeaders.UserAgent, WEB_USER_AGENT)
            }
            if (!response.status.isSuccess()) {
                throw Exception("Ошибка загрузки чанка SoundCloud: HTTP ${response.status.value}")
            }
            val chunk = response.bodyAsBytes()
            if (chunk.isEmpty()) break
            val copyLen = minOf(chunk.size, (total - offset).toInt())
            chunk.copyInto(output, destinationOffset = offset.toInt(), startIndex = 0, endIndex = copyLen)
            offset += copyLen
        }

        if (offset < total) {
            throw Exception("Загружено $offset из $total байт аудиопотока SoundCloud")
        }

        CoreLogger.i("SoundCloudClient", "Трек sc:$scTrackId полностью загружен ($total байт)")
        return DownloadedTrackAudio(result = output, type = meta.codec, bitrate = meta.bitrate)
    }

    private suspend fun fetchTrackTranscodings(scTrackId: String): List<TranscodingInfo> {
        for (attempt in 1..2) {
            val clientId = ensureClientId(forceRefresh = attempt > 1)
            val response = getHttpClient().get("$API_BASE/tracks/$scTrackId") {
                header(HttpHeaders.UserAgent, WEB_USER_AGENT)
                parameter("client_id", clientId)
            }
            if ((response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) && attempt == 1) {
                continue
            }
            if (!response.status.isSuccess()) {
                throw Exception("SoundCloud track API вернул HTTP ${response.status.value}")
            }
            val obj = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val trackAuth = obj["track_authorization"]?.jsonPrimitive?.contentOrNull
            val list = parseTranscodings(obj["media"]?.jsonObject, trackAuth)
            transcodingsCache[scTrackId] = list
            return list
        }
        return emptyList()
    }

    private suspend fun resolveTranscodingStreamUrl(info: TranscodingInfo): String {
        for (attempt in 1..2) {
            val clientId = ensureClientId(forceRefresh = attempt > 1)
            val queryParts = buildList {
                add("client_id=$clientId")
                info.trackAuthorization?.takeIf { it.isNotBlank() }?.let {
                    add("track_authorization=$it")
                }
            }.joinToString("&")
            val sep = if ('?' in info.url) '&' else '?'
            val fullUrl = "${info.url}$sep$queryParts"

            val response = getHttpClient().get(fullUrl) {
                header(HttpHeaders.UserAgent, WEB_USER_AGENT)
                header(HttpHeaders.Origin, "https://soundcloud.com")
                header(HttpHeaders.Referrer, "https://soundcloud.com/")
            }
            if ((response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) && attempt == 1) {
                continue
            }
            if (!response.status.isSuccess()) {
                val errBody = runCatching { response.bodyAsText().take(200) }.getOrDefault("")
                CoreLogger.w(
                    "SoundCloudClient",
                    "Transcoding HTTP ${response.status.value} для ${info.url} (auth=${!info.trackAuthorization.isNullOrBlank()}): $errBody"
                )
                throw Exception("SoundCloud transcoding вернул HTTP ${response.status.value}")
            }
            val obj = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: throw Exception("SoundCloud не вернул ссылку на аудиопоток")
            return url
        }
        throw Exception("Не удалось получить ссылку на аудиопоток SoundCloud")
    }

    private suspend fun downloadHlsStream(m3u8Url: String): ByteArray {
        val manifestResponse = getHttpClient().get(m3u8Url) {
            header(HttpHeaders.UserAgent, WEB_USER_AGENT)
        }
        if (!manifestResponse.status.isSuccess()) {
            throw Exception("Ошибка загрузки HLS манифеста SoundCloud: HTTP ${manifestResponse.status.value}")
        }
        val manifestText = manifestResponse.bodyAsText()
        val initUrl = EXT_X_MAP_URI_REGEX.find(manifestText)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { resolveRelativeUrl(m3u8Url, it) }

        val mediaSegmentUrls = manifestText
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { resolveRelativeUrl(m3u8Url, it) }
            .toList()
        if (mediaSegmentUrls.isEmpty()) {
            throw Exception("Пустой HLS манифест SoundCloud")
        }

        val allUrls = if (initUrl != null) listOf(initUrl) + mediaSegmentUrls else mediaSegmentUrls

        val semaphore = Semaphore(6)
        val chunks = coroutineScope {
            allUrls.map { segUrl ->
                async {
                    semaphore.withPermit {
                        val segResponse = getHttpClient().get(segUrl) {
                            header(HttpHeaders.UserAgent, WEB_USER_AGENT)
                        }
                        if (!segResponse.status.isSuccess()) {
                            throw Exception("Ошибка загрузки сегмента SoundCloud HLS: HTTP ${segResponse.status.value}")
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
        val manifestDurationMs = parseManifestDurationMs(manifestText)
        if (manifestDurationMs > 0L) {
            patchEmptyMp4MvhdDuration(result, manifestDurationMs)
        }
        return result
    }

    fun parseManifestDurationMs(manifestText: String): Long {
        var totalSec = 0.0
        for (line in manifestText.lineSequence()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("#EXTINF:")) continue
            val sec = trimmed.removePrefix("#EXTINF:")
                .substringBefore(',')
                .trim()
                .toDoubleOrNull()
                ?: continue
            if (sec > 0.0) totalSec += sec
        }
        return (totalSec * 1000.0).toLong()
    }

    fun patchEmptyMp4MvhdDuration(data: ByteArray, durationMs: Long) {
        if (durationMs <= 0L || data.size < 32) return
        var pos = 0
        while (pos + 8 <= data.size) {
            val boxSize = readUint32Be(data, pos)
            if (boxSize < 8L || pos + boxSize > data.size) break
            val sizeInt = boxSize.toInt()
            if (data[pos + 4] == 'm'.code.toByte() &&
                data[pos + 5] == 'o'.code.toByte() &&
                data[pos + 6] == 'o'.code.toByte() &&
                data[pos + 7] == 'v'.code.toByte()
            ) {
                var childPos = pos + 8
                val moovEnd = pos + sizeInt
                while (childPos + 8 <= moovEnd) {
                    val childSize = readUint32Be(data, childPos)
                    if (childSize < 8L || childPos + childSize > moovEnd) break
                    if (data[childPos + 4] == 'm'.code.toByte() &&
                        data[childPos + 5] == 'v'.code.toByte() &&
                        data[childPos + 6] == 'h'.code.toByte() &&
                        data[childPos + 7] == 'd'.code.toByte()
                    ) {
                        val content = childPos + 8
                        val childEnd = childPos + childSize.toInt()
                        if (content + 20 <= childEnd) {
                            val version = data[content].toInt() and 0xFF
                            if (version == 0 && content + 20 <= childEnd) {
                                val timescale = readUint32Be(data, content + 12)
                                val currentDur = readUint32Be(data, content + 16)
                                if (timescale > 0L && currentDur == 0L) {
                                    val newDur = (durationMs * timescale) / 1000L
                                    writeUint32Be(data, content + 16, newDur)
                                }
                            } else if (version == 1 && content + 32 <= childEnd) {
                                val timescale = readUint32Be(data, content + 20)
                                val currentDur = readInt64Be(data, content + 24)
                                if (timescale > 0L && currentDur == 0L) {
                                    val newDur = (durationMs * timescale) / 1000L
                                    writeInt64Be(data, content + 24, newDur)
                                }
                            }
                        }
                        return
                    }
                    childPos += childSize.toInt()
                }
                return
            }
            pos += sizeInt
        }
    }

    private fun readUint32Be(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)

    private fun writeUint32Be(data: ByteArray, offset: Int, value: Long) {
        data[offset] = ((value ushr 24) and 0xFF).toByte()
        data[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        data[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 3] = (value and 0xFF).toByte()
    }

    private fun readInt64Be(data: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return v
    }

    private fun writeInt64Be(data: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            data[offset + i] = ((value ushr ((7 - i) * 8)) and 0xFF).toByte()
        }
    }

    private fun resolveRelativeUrl(baseUrl: String, ref: String): String {
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref
        val baseDir = baseUrl.substringBefore('?').substringBeforeLast('/')
        return if (ref.startsWith('/')) {
            val schemeEnd = baseUrl.indexOf("://")
            val hostEnd = if (schemeEnd >= 0) baseUrl.indexOf('/', schemeEnd + 3) else -1
            val origin = if (hostEnd >= 0) baseUrl.substring(0, hostEnd) else baseUrl
            "$origin$ref"
        } else {
            "$baseDir/$ref"
        }
    }

    private suspend fun probeContentLength(url: String): Long {
        val headResponse = runCatching {
            getHttpClient().head(url) {
                header(HttpHeaders.UserAgent, WEB_USER_AGENT)
            }
        }.getOrNull()
        val headLen = headResponse?.headers?.get(HttpHeaders.ContentLength)?.toLongOrNull()
        if (headLen != null && headLen > 0L) return headLen

        val rangeResponse = getHttpClient().get(url) {
            header(HttpHeaders.Range, "bytes=0-0")
            header(HttpHeaders.UserAgent, WEB_USER_AGENT)
        }
        val contentRange = rangeResponse.headers[HttpHeaders.ContentRange]
        if (contentRange != null && contentRange.contains('/')) {
            val total = contentRange.substringAfter('/').trim().toLongOrNull()
            if (total != null && total > 0L) return total
        }
        return rangeResponse.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L
    }

    companion object {
        private const val HOME_URL = "https://soundcloud.com/"
        private const val API_BASE = "https://api-v2.soundcloud.com"
        const val HLS_URL_PREFIX = "sc-hls:"
        private const val DOWNLOAD_CHUNK_BYTES = 512 * 1024L
        internal const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

        private val SCRIPT_URL_REGEX = Regex("""https://a-v2\.sndcdn\.com/assets/[^"'\s]+\.js""")
        private val EXT_X_MAP_URI_REGEX = Regex("""#EXT-X-MAP:[^\n]*URI="([^"]+)"""")
        private val CLIENT_ID_PATTERNS = listOf(
            Regex("""client_id\s*:\s*["']([a-zA-Z0-9]{20,40})["']"""),
            Regex("""client_id=([a-zA-Z0-9]{20,40})"""),
        )

        fun extractClientIdFromText(text: String): String? {
            for (pattern in CLIENT_ID_PATTERNS) {
                val match = pattern.find(text)?.groupValues?.getOrNull(1)
                if (!match.isNullOrBlank()) return match
            }
            return null
        }

        fun upscaleArtworkUrl(url: String): String =
            url.replace("-large.", "-t500x500.")
    }
}
