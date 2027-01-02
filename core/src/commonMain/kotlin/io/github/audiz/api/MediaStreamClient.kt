package io.github.audiz.api

import io.github.audiz.core.CoreLogger
import io.github.audiz.core.parseTrackDownloadInfo
import io.github.audiz.external.RemoteAudioResolveMode
import io.github.audiz.external.RemoteAudioStreamResolver
import io.github.audiz.external.RemoteResolvedAudioStream
import io.github.audiz.external.censor.TrackOverrideProvider
import io.github.audiz.external.censor.detectAudioContainerFromHeader
import io.github.audiz.external.extractSoundCloudTrackId
import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.external.isExternalMediaUrl
import io.github.audiz.external.isSoundCloudMediaUrl
import io.github.audiz.external.isYouTubeMediaUrl
import io.github.audiz.external.soundcloud.SoundCloudClient
import io.github.audiz.external.youtube.YouTubeMusicClient
import io.github.audiz.models.BatchDownloadResponse
import io.github.audiz.models.BatchTrackDownloadInfo
import io.github.audiz.models.DownloadedTrackAudio
import io.github.audiz.models.TrackStreamMeta
import io.github.audiz.models.isLocalTrackId
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

class MediaStreamClient(
    private val context: ApiSessionContext,
    private val getExternalClient: () -> HttpClient = { context.client },
    private val youTubeClient: YouTubeMusicClient = YouTubeMusicClient(getExternalClient),
    private val soundCloudClient: SoundCloudClient = SoundCloudClient(getExternalClient),
) {
    private val client get() = context.client

    @kotlin.concurrent.Volatile
    private var youtubeMediaEnabled: Boolean = true

    @kotlin.concurrent.Volatile
    private var soundCloudMediaEnabled: Boolean = true

    @kotlin.concurrent.Volatile
    private var trackOverrideProvider: TrackOverrideProvider? = null

    @kotlin.concurrent.Volatile
    private var remoteAudioStreamResolver: RemoteAudioStreamResolver? = null

    private val remoteStreamMutex = Mutex()
    private val remoteUrlToTrackId = LinkedHashMap<String, String>()
    private val remoteRefreshedUrls = LinkedHashMap<String, String>()

    @kotlin.concurrent.Volatile
    private var resolvedCoverByYtVideoId: Map<String, String> = emptyMap()

    fun updateExternalSources(youtubeEnabled: Boolean, soundCloudEnabled: Boolean) {
        youtubeMediaEnabled = youtubeEnabled
        soundCloudMediaEnabled = soundCloudEnabled
    }

    fun updateTrackOverrideProvider(provider: TrackOverrideProvider?) {
        trackOverrideProvider = provider
    }

    fun setRemoteAudioStreamResolver(resolver: RemoteAudioStreamResolver?) {
        remoteAudioStreamResolver = resolver
    }

    fun hasTrackOverride(trackId: String): Boolean =
        trackOverrideProvider?.takeIf { it.isEnabled }?.resolveAudioUrl(trackId) != null

    private fun resolveOverrideAudioUrl(trackId: String): String? =
        trackOverrideProvider?.takeIf { it.isEnabled }?.resolveAudioUrl(trackId)

    private fun isOverrideAudioUrl(url: String): Boolean =
        trackOverrideProvider?.let { it.isEnabled && it.isKnownOverrideUrl(url) } == true

    fun isImageUrlAllowed(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        if (isLocalTrackId(trimmed)) return true
        if (isYouTubeMediaUrl(trimmed) && !youtubeMediaEnabled) {
            val videoId = extractYouTubeImageVideoId(trimmed)
            return videoId != null && resolvedCoverByYtVideoId.containsKey(videoId)
        }
        if (isSoundCloudMediaUrl(trimmed) && !soundCloudMediaEnabled) return false
        return true
    }

    private fun HttpRequestBuilder.applyAuthHeaders() {
        with(context) { applyAuthHeaders() }
    }

    suspend fun downloadTrackAudio(
        trackId: String,
        quality: String = "1",
        customTimestamp: String? = null,
        bypassOverride: Boolean = false,
    ): DownloadedTrackAudio {
        extractYouTubeVideoId(trackId)?.let { videoId ->
            return downloadYouTubeOrRemoteAudio(trackId, videoId)
        }
        extractSoundCloudTrackId(trackId)?.let { scId ->
            return soundCloudClient.downloadTrackAudio(scId)
        }
        if (!bypassOverride) {
            resolveOverrideAudioUrl(trackId)?.let { overrideUrl ->
                downloadOverrideTrackAudio(trackId, overrideUrl)?.let { return it }
            }
        }
        val timestamp = customTimestamp ?: (io.ktor.util.date.getTimeMillis() / 1000).toString()

        var fileInfoUrl = context.trackSigner.signTrackUrl(trackId, quality, timestamp)
            ?: throw Exception("Не удалось получить ссылку на трек")

        if (fileInfoUrl.contains("sign=")) {
            val urlParts = fileInfoUrl.split("sign=")
            val baseUrl = urlParts[0]
            val sign = urlParts[1]
            val encodedSign = sign.replace("+", "%2B").replace("/", "%2F").replace("=", "%3D")
            fileInfoUrl = "${baseUrl}sign=$encodedSign"
        }

        try {
            val response: HttpResponse = client.get(fileInfoUrl) {
                applyAuthHeaders()
                headers["x-yandex-music-client"] = "YandexMusicWebNext/1.0.0"
                header("x-yandex-music-without-invocation-info", "1")
            }

            CoreLogger.i("MediaStreamClient", "Сервер ответил get-file-info. Статус: ${response.status}")

            val rawJsonText = response.bodyAsText()
            if (response.status.value !in 200..299) {
                CoreLogger.e("MediaStreamClient", "Ошибка получения get-file-info: ${response.status} ($rawJsonText)")
                throw Exception("Сервер вернул ошибку ${response.status}: $rawJsonText")
            }

            val parsedInfo = parseTrackDownloadInfo(rawJsonText)
                ?: throw Exception("Не удалось распарсить JSON метаданных: $rawJsonText")

            CoreLogger.d("MediaStreamClient", "Старт загрузки аудиопотока...")
            val streamBytes: ByteArray = client.get(parsedInfo.url).bodyAsBytes()
            CoreLogger.i("MediaStreamClient", "Аудиопоток успешно загружен. Размер: ${streamBytes.size} байт")

            val processedAudio = decryptAesCtr(streamBytes, io.ktor.util.hex(parsedInfo.hex), ByteArray(16))

            var bitrate: Int? = null
            try {
                val json = Json { ignoreUnknownKeys = true }
                val root = json.parseToJsonElement(rawJsonText).jsonObject
                val resultArray = root["result"] as? JsonArray
                if (resultArray != null && resultArray.isNotEmpty()) {
                    val item = resultArray[0].jsonObject
                    bitrate = item["bitrateInKbps"]?.jsonPrimitive?.content?.toIntOrNull()
                        ?: item["bitrate"]?.jsonPrimitive?.content?.toIntOrNull()
                } else {
                    val resultObj = (root["result"] as? JsonObject)
                        ?: (root["downloadInfo"] as? JsonObject)
                        ?: root
                    bitrate = resultObj["bitrateInKbps"]?.jsonPrimitive?.content?.toIntOrNull()
                        ?: resultObj["bitrate"]?.jsonPrimitive?.content?.toIntOrNull()
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                CoreLogger.e("MediaStreamClient", "Не удалось распарсить битрейт: ${e.message}", e)
            }

            if (bitrate == null && parsedInfo.type.contains("-")) {
                val candidate = parsedInfo.type.substringAfter("-").substringBefore("-").toIntOrNull()
                if (candidate != null && candidate in 32..1000) {
                    bitrate = candidate
                }
            }

            return DownloadedTrackAudio(processedAudio, parsedInfo.type, bitrate)

        } catch (networkException: Throwable) {
            if (networkException is CancellationException) throw networkException
            CoreLogger.e("MediaStreamClient", "Сетевая ошибка при загрузке аудиопотока: ${networkException.message}")
            throw networkException
        }
    }

    suspend fun getTrackStreamMeta(
        trackId: String,
        quality: String = "1",
        customTimestamp: String? = null
    ): TrackStreamMeta {
        extractYouTubeVideoId(trackId)?.let { videoId ->
            return resolveYouTubeOrRemoteStreamMeta(trackId, videoId)
        }
        extractSoundCloudTrackId(trackId)?.let { scId ->
            return soundCloudClient.getTrackStreamMeta(scId)
        }
        resolveOverrideAudioUrl(trackId)?.let { overrideUrl ->
            fetchOverrideTrackStreamMeta(trackId, overrideUrl)?.let { return it }
        }
        val timestamp = customTimestamp ?: (io.ktor.util.date.getTimeMillis() / 1000).toString()
        var fileInfoUrl = context.trackSigner.signTrackUrl(trackId, quality, timestamp)
            ?: throw Exception("Не удалось получить ссылку на поток")

        if (fileInfoUrl.contains("sign=")) {
            val urlParts = fileInfoUrl.split("sign=")
            val baseUrl = urlParts[0]
            val sign = urlParts[1]
            val encodedSign = sign.replace("+", "%2B").replace("/", "%2F").replace("=", "%3D")
            fileInfoUrl = "${baseUrl}sign=$encodedSign"
        }

        val response: HttpResponse = client.get(fileInfoUrl) {
            applyAuthHeaders()
            headers["x-yandex-music-client"] = "YandexMusicWebNext/1.0.0"
            header("x-yandex-music-without-invocation-info", "1")
        }

        val rawJsonText = response.bodyAsText()
        val parsedInfo = parseTrackDownloadInfo(rawJsonText)
            ?: throw Exception("Не удалось распарсить JSON метаданных скачивания трека")

        var bitrate: Int? = null
        try {
            val json = Json { ignoreUnknownKeys = true }
            val root = json.parseToJsonElement(rawJsonText).jsonObject
            val resultArray = root["result"] as? JsonArray
            if (resultArray != null && resultArray.isNotEmpty()) {
                val item = resultArray[0].jsonObject
                bitrate = item["bitrateInKbps"]?.jsonPrimitive?.content?.toIntOrNull()
                    ?: item["bitrate"]?.jsonPrimitive?.content?.toIntOrNull()
            } else {
                val resultObj = (root["result"] as? JsonObject)
                    ?: (root["downloadInfo"] as? JsonObject)
                    ?: root
                bitrate = resultObj["bitrateInKbps"]?.jsonPrimitive?.content?.toIntOrNull()
                    ?: resultObj["bitrate"]?.jsonPrimitive?.content?.toIntOrNull()
            }
        } catch (e: Exception) { if (e is CancellationException) throw e }

        if (bitrate == null && parsedInfo.type.contains("-")) {
            val candidate = parsedInfo.type.substringAfter("-").substringBefore("-").toIntOrNull()
            if (candidate != null && candidate in 32..1000) {
                bitrate = candidate
            }
        }

        val sizeResponse = client.get(parsedInfo.url) {
            header("Range", "bytes=0-0")
        }
        val totalSizeBytes = when (sizeResponse.status) {
            HttpStatusCode.PartialContent -> sizeResponse.headers["Content-Range"]
                ?.substringAfterLast('/', missingDelimiterValue = "")?.trim()?.toLongOrNull()
            HttpStatusCode.OK -> sizeResponse.headers["Content-Length"]?.toLongOrNull()
            else -> null
        }
        check(totalSizeBytes != null && totalSizeBytes > 0L) { "Не удалось определить размер аудиопотока" }

        return TrackStreamMeta(
            directUrl = parsedInfo.url,
            aesKey = io.ktor.util.hex(parsedInfo.hex),
            codec = parsedInfo.type,
            bitrate = bitrate,
            totalSizeBytes = totalSizeBytes
        )
    }

    suspend fun fetchEncryptedRange(directUrl: String, startByte: Long, endByte: Long): ByteArray {
        if (directUrl.startsWith(SoundCloudClient.HLS_URL_PREFIX)) {
            return soundCloudClient.readHlsRange(directUrl, startByte, endByte)
        }
        if (youTubeClient.isGatewayStreamUrl(directUrl)) {
            return youTubeClient.fetchGatewayRange(directUrl, startByte, endByte)
        }
        val remoteTrackId = remoteStreamMutex.withLock { remoteUrlToTrackId[directUrl] }
        if (remoteTrackId != null) {
            return fetchRemoteResolvedRange(remoteTrackId, directUrl, startByte, endByte)
        }
        val isOverride = isOverrideAudioUrl(directUrl)
        val external = isExternalMediaUrl(directUrl) || isOverride
        val isGoogleVideo = "googlevideo.com" in directUrl.lowercase()
        var currentBaseUrl = if (isGoogleVideo) youTubeClient.resolveCurrentUrl(directUrl) else directUrl
        val maxAttempts = when {
            isGoogleVideo -> 3
            external -> 3
            else -> 1
        }

        for (attempt in 1..maxAttempts) {
            val httpClient = if (external) getExternalClient() else client
            val requestUrl = if (isGoogleVideo) {
                YouTubeMusicClient.appendRangeQuery(currentBaseUrl, startByte, endByte)
            } else {
                currentBaseUrl
            }
            try {
                val response = httpClient.get(requestUrl) {
                    if (!isGoogleVideo) {
                        header("Range", "bytes=$startByte-$endByte")
                    }
                    if (isGoogleVideo) {
                        header(HttpHeaders.UserAgent, youTubeClient.userAgentForUrl(currentBaseUrl))
                    } else if (external) {
                        header(HttpHeaders.UserAgent, SoundCloudClient.WEB_USER_AGENT)
                    }
                }
                if (response.status.isSuccess()) {
                    val bytes = response.bodyAsBytes()
                    if (!isGoogleVideo && response.status == HttpStatusCode.OK && startByte > 0L) {
                        val from = startByte.toInt().coerceAtMost(bytes.size)
                        val to = (endByte + 1L).toInt().coerceIn(from, bytes.size)
                        return if (from < to) bytes.copyOfRange(from, to) else ByteArray(0)
                    }
                    if (bytes.isNotEmpty() || attempt == maxAttempts) {
                        return bytes
                    }
                } else {
                    CoreLogger.w(
                        "MediaStreamClient",
                        "Range request failed (attempt $attempt/$maxAttempts) with HTTP ${response.status.value} for bytes=$startByte-$endByte"
                    )
                    if (isGoogleVideo && response.status == HttpStatusCode.Forbidden && attempt < maxAttempts) {
                        val refreshed = youTubeClient.refreshStreamUrl(currentBaseUrl)
                        if (refreshed != null) {
                            currentBaseUrl = refreshed
                            continue
                        }
                    }
                    if (response.status.value in 400..499 && response.status.value != 408 && response.status.value != 429) {
                        return ByteArray(0)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CoreLogger.w(
                    "MediaStreamClient",
                    "Range request error (attempt $attempt/$maxAttempts) for bytes=$startByte-$endByte: ${e.message}"
                )
                if (attempt == maxAttempts) return ByteArray(0)
            }
            if (attempt < maxAttempts) {
                kotlinx.coroutines.delay(200L * attempt)
            }
        }
        return ByteArray(0)
    }

    suspend fun fetchImageBytes(url: String): ByteArray? {
        val cleanUrl = if (!url.startsWith("http://") && !url.startsWith("https://")) "https://$url" else url
        if (!isImageUrlAllowed(cleanUrl)) return null
        val isYtImage = isYouTubeMediaUrl(cleanUrl)
        val resolvedCoverUrl = if (isYtImage) {
            extractYouTubeImageVideoId(cleanUrl)?.let { resolvedCoverByYtVideoId[it] }
        } else {
            null
        }
        if (resolvedCoverUrl != null) {
            fetchDirectImageBytes(resolvedCoverUrl)?.let { return it }
            if (!youtubeMediaEnabled) return null
        }
        if (isYtImage && !youtubeMediaEnabled) return null
        if (isYtImage && youTubeClient.isGatewayConfigured) {
            return youTubeClient.fetchGatewayImage(cleanUrl)
        }
        return try {
            val external = isExternalMediaUrl(cleanUrl)
            val httpClient = if (external) getExternalClient() else client
            httpClient.get(cleanUrl) {
                timeout {
                    requestTimeoutMillis = if (external) 15_000 else 6_000
                    connectTimeoutMillis = if (external) 10_000 else 4_000
                    socketTimeoutMillis = if (external) 15_000 else 6_000
                }
            }.bodyAsBytes()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.e("MediaStreamClient", "Ошибка загрузки изображения $url: ${e.message}", e)
            null
        }
    }

    private suspend fun fetchDirectImageBytes(url: String): ByteArray? {
        return try {
            val resp = client.get(url) {
                header(HttpHeaders.UserAgent, SoundCloudClient.WEB_USER_AGENT)
                timeout {
                    requestTimeoutMillis = 8_000
                    connectTimeoutMillis = 5_000
                    socketTimeoutMillis = 8_000
                }
            }
            if (resp.status.isSuccess()) resp.bodyAsBytes().takeIf { it.isNotEmpty() } else null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * ⚡ Пакетное получение метаданных и ссылок прямого аудиопотока для списка треков (до 10 треков за раз)
     */
    suspend fun getBatchTrackDownloadInfo(
        trackIds: List<String>,
        quality: String = "1",
        customTimestamp: String? = null
    ): Map<String, BatchTrackDownloadInfo> {
        val limitedIds = trackIds.filter { it.isNotBlank() }.take(10)
        if (limitedIds.isEmpty()) return emptyMap()

        val resultMap = mutableMapOf<String, BatchTrackDownloadInfo>()
        val remainingIds = mutableListOf<String>()
        for (id in limitedIds) {
            val overrideUrl = resolveOverrideAudioUrl(id)
            if (overrideUrl != null) {
                val baseId = id.substringBefore(':')
                val info = BatchTrackDownloadInfo(
                    trackId = baseId,
                    codec = "mp3",
                    bitrate = null,
                    key = "",
                    url = overrideUrl,
                    realId = baseId,
                )
                resultMap[id] = info
                resultMap[baseId] = info
            } else {
                remainingIds.add(id)
            }
        }
        if (remainingIds.isEmpty()) return resultMap

        val timestamp = customTimestamp ?: (io.ktor.util.date.getTimeMillis() / 1000).toString()
        val param = remainingIds.joinToString(",")
        var batchUrl = context.trackSigner.signBatchUrl(param, quality, timestamp) ?: return resultMap

        if (batchUrl.contains("sign=")) {
            val urlParts = batchUrl.split("sign=")
            val baseUrl = urlParts[0]
            val sign = urlParts[1]
            val encodedSign = sign.replace("+", "%2B").replace("/", "%2F").replace("=", "%3D")
            batchUrl = "${baseUrl}sign=$encodedSign"
        }

        return try {
            val response: HttpResponse = client.get(batchUrl) {
                applyAuthHeaders()
                headers["x-yandex-music-client"] = "YandexMusicWebNext/1.0.0"
                header("x-yandex-music-without-invocation-info", "1")
            }

            if (response.status.value !in 200..299) {
                CoreLogger.e("MediaStreamClient", "Ошибка get-file-info/batch: ${response.status}")
                return resultMap
            }

            val rawJson = response.bodyAsText()
            val batchResponse = context.json.decodeFromString<BatchDownloadResponse>(rawJson)
            for (item in batchResponse.downloadInfos) {
                resultMap[item.trackId] = item
                if (!item.realId.isNullOrBlank()) {
                    resultMap[item.realId] = item
                }
            }
            resultMap
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            CoreLogger.e("MediaStreamClient", "Исключение при пакетном запросе ссылок: ${e.message}")
            resultMap
        }
    }

    suspend fun downloadTrackAudioFromInfo(info: BatchTrackDownloadInfo): DownloadedTrackAudio {
        if (info.key.isBlank()) {
            downloadOverrideTrackAudio(info.trackId, info.url)?.let { return it }
            return downloadTrackAudio(info.trackId, bypassOverride = true)
        }
        val streamBytes: ByteArray = client.get(info.url).bodyAsBytes()
        val processedAudio = decryptAesCtr(streamBytes, io.ktor.util.hex(info.key), ByteArray(16))
        return DownloadedTrackAudio(processedAudio, info.codec, info.bitrate)
    }

    private suspend fun fetchOverrideTrackStreamMeta(trackId: String, overrideUrl: String): TrackStreamMeta? {
        return try {
            val response = getExternalClient().get(overrideUrl) {
                header("Range", "bytes=0-31")
                timeout {
                    requestTimeoutMillis = 12_000
                    connectTimeoutMillis = 8_000
                    socketTimeoutMillis = 12_000
                }
            }
            if (!response.status.isSuccess()) {
                CoreLogger.w("FckCensor", "Внешняя замена недоступна (HTTP ${response.status.value}) для $trackId, возврат к штатному потоку")
                return null
            }
            val totalSizeBytes = when (response.status) {
                HttpStatusCode.PartialContent -> response.headers["Content-Range"]
                    ?.substringAfterLast('/', missingDelimiterValue = "")?.trim()?.toLongOrNull()
                HttpStatusCode.OK -> response.headers["Content-Length"]?.toLongOrNull()
                else -> null
            }
            val headBytes = response.bodyAsBytes()
            val resolvedSize = totalSizeBytes ?: headBytes.size.toLong()
            if (resolvedSize <= 0L) return null
            val detected = detectAudioContainerFromHeader(headBytes)
            CoreLogger.i("FckCensor", "Поток через замену: trackId=$trackId, codec=${detected.codec}, size=$resolvedSize")
            TrackStreamMeta(
                directUrl = overrideUrl,
                aesKey = ByteArray(0),
                codec = detected.codec,
                bitrate = null,
                totalSizeBytes = resolvedSize,
                isExternalOverride = true,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.w("FckCensor", "Ошибка внешней замены для $trackId (${e.message}), возврат к штатному потоку")
            null
        }
    }

    private suspend fun downloadOverrideTrackAudio(trackId: String, overrideUrl: String): DownloadedTrackAudio? {
        return try {
            val response = getExternalClient().get(overrideUrl) {
                timeout {
                    requestTimeoutMillis = 60_000
                    connectTimeoutMillis = 10_000
                    socketTimeoutMillis = 30_000
                }
            }
            if (!response.status.isSuccess()) {
                CoreLogger.w("FckCensor", "Внешняя замена недоступна при скачивании (HTTP ${response.status.value}) для $trackId")
                return null
            }
            val bytes = response.bodyAsBytes()
            if (bytes.isEmpty()) return null
            val detected = detectAudioContainerFromHeader(bytes)
            CoreLogger.i("FckCensor", "Скачивание через замену: trackId=$trackId, codec=${detected.codec}, size=${bytes.size}")
            DownloadedTrackAudio(bytes, detected.codec, bitrate = null, isExternalOverride = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.w("FckCensor", "Ошибка скачивания внешней замены для $trackId (${e.message}), возврат к штатному потоку")
            null
        }
    }

    private suspend fun resolveYouTubeOrRemoteStreamMeta(trackId: String, videoId: String): TrackStreamMeta {
        val mode = remoteAudioStreamResolver?.mode() ?: RemoteAudioResolveMode.OFF
        if (mode == RemoteAudioResolveMode.PREFER) {
            tryResolveRemoteAudio(trackId, videoId)?.let { return it.toTrackStreamMeta() }
            if (!youtubeMediaEnabled) {
                throw IllegalStateException("Аудиопоток временно недоступен")
            }
            return youTubeClient.getTrackStreamMeta(videoId)
        }
        if (mode == RemoteAudioResolveMode.FALLBACK_ONLY && !youtubeMediaEnabled) {
            tryResolveRemoteAudio(trackId, videoId)?.let { return it.toTrackStreamMeta() }
            throw IllegalStateException("Аудиопоток временно недоступен")
        }
        return try {
            youTubeClient.getTrackStreamMeta(videoId)
        } catch (e: CancellationException) {
            throw e
        } catch (ytError: Throwable) {
            if (mode == RemoteAudioResolveMode.FALLBACK_ONLY) {
                tryResolveRemoteAudio(trackId, videoId)?.let { return it.toTrackStreamMeta() }
            }
            throw ytError
        }
    }

    private suspend fun downloadYouTubeOrRemoteAudio(trackId: String, videoId: String): DownloadedTrackAudio {
        val mode = remoteAudioStreamResolver?.mode() ?: RemoteAudioResolveMode.OFF
        if (mode == RemoteAudioResolveMode.PREFER) {
            tryResolveRemoteAudio(trackId, videoId)?.let { resolved ->
                downloadDirectRemoteAudio(trackId, resolved)?.let { return it }
            }
            if (!youtubeMediaEnabled) {
                throw IllegalStateException("Аудиопоток временно недоступен")
            }
            return youTubeClient.downloadTrackAudio(videoId)
        }
        if (mode == RemoteAudioResolveMode.FALLBACK_ONLY && !youtubeMediaEnabled) {
            tryResolveRemoteAudio(trackId, videoId)?.let { resolved ->
                downloadDirectRemoteAudio(trackId, resolved)?.let { return it }
            }
            throw IllegalStateException("Аудиопоток временно недоступен")
        }
        return try {
            youTubeClient.downloadTrackAudio(videoId)
        } catch (e: CancellationException) {
            throw e
        } catch (ytError: Throwable) {
            if (mode == RemoteAudioResolveMode.FALLBACK_ONLY) {
                tryResolveRemoteAudio(trackId, videoId)?.let { resolved ->
                    downloadDirectRemoteAudio(trackId, resolved)?.let { return it }
                }
            }
            throw ytError
        }
    }

    private suspend fun tryResolveRemoteAudio(
        trackId: String,
        videoId: String,
        forceRefresh: Boolean = false,
    ): RemoteResolvedAudioStream? {
        val resolver = remoteAudioStreamResolver ?: return null
        val resolved = try {
            resolver.resolveForTrack(trackId, forceRefresh = forceRefresh)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            CoreLogger.w("MediaStreamClient", "Ошибка удалённого подбора потока для $trackId: ${e.message}")
            return null
        } ?: return null

        if (resolved.streamUrl.isBlank() || resolved.contentLength <= 0L) return null
        rememberRemoteStream(trackId, videoId, resolved)
        CoreLogger.i(
            "MediaStreamClient",
            "Удалённый аудиопоток получен: trackId=$trackId, codec=${resolved.codec}, bitrate=${resolved.bitrateKbps}, size=${resolved.contentLength}",
        )
        return resolved
    }

    private suspend fun rememberRemoteStream(
        trackId: String,
        videoId: String?,
        resolved: RemoteResolvedAudioStream,
    ) {
        remoteStreamMutex.withLock {
            remoteUrlToTrackId.remove(resolved.streamUrl)
            remoteUrlToTrackId[resolved.streamUrl] = trackId
            while (remoteUrlToTrackId.size > MAX_REMOTE_STREAM_ENTRIES) {
                val oldest = remoteUrlToTrackId.entries.firstOrNull()?.key ?: break
                remoteUrlToTrackId.remove(oldest)
            }
            val cover = resolved.coverUrl?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            if (!videoId.isNullOrBlank() && cover != null) {
                val next = LinkedHashMap(resolvedCoverByYtVideoId)
                next.remove(videoId)
                next[videoId] = cover
                while (next.size > MAX_REMOTE_STREAM_ENTRIES) {
                    val oldest = next.entries.firstOrNull()?.key ?: break
                    next.remove(oldest)
                }
                resolvedCoverByYtVideoId = next
            }
        }
    }

    private suspend fun fetchRemoteResolvedRange(
        trackId: String,
        initialUrl: String,
        startByte: Long,
        endByte: Long,
    ): ByteArray {
        var currentUrl = remoteStreamMutex.withLock { remoteRefreshedUrls[initialUrl] ?: initialUrl }
        var refreshedOnce = false
        val maxAttempts = 3

        for (attempt in 1..maxAttempts) {
            try {
                val response = client.get(currentUrl) {
                    header("Range", "bytes=$startByte-$endByte")
                    header(HttpHeaders.UserAgent, SoundCloudClient.WEB_USER_AGENT)
                    timeout {
                        requestTimeoutMillis = 15_000
                        connectTimeoutMillis = 8_000
                        socketTimeoutMillis = 15_000
                    }
                }
                if (response.status.isSuccess()) {
                    val bytes = response.bodyAsBytes()
                    if (response.status == HttpStatusCode.OK && startByte > 0L) {
                        val from = startByte.toInt().coerceAtMost(bytes.size)
                        val to = (endByte + 1L).toInt().coerceIn(from, bytes.size)
                        return if (from < to) bytes.copyOfRange(from, to) else ByteArray(0)
                    }
                    if (bytes.isNotEmpty() || attempt == maxAttempts) {
                        return bytes
                    }
                } else {
                    val code = response.status.value
                    CoreLogger.w(
                        "MediaStreamClient",
                        "Remote range request failed (attempt $attempt/$maxAttempts) HTTP $code for bytes=$startByte-$endByte",
                    )
                    if (!refreshedOnce && (code == 403 || code == 404 || code == 410) && attempt < maxAttempts) {
                        refreshedOnce = true
                        val refreshed = refreshDeadRemoteUrl(trackId, initialUrl, currentUrl)
                        if (refreshed != null) {
                            currentUrl = refreshed
                            continue
                        }
                    }
                    if (code in 400..499 && code != 408 && code != 429) {
                        return ByteArray(0)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CoreLogger.w(
                    "MediaStreamClient",
                    "Remote range error (attempt $attempt/$maxAttempts) for bytes=$startByte-$endByte: ${e.message}",
                )
                if (attempt == maxAttempts) return ByteArray(0)
            }
            if (attempt < maxAttempts) {
                kotlinx.coroutines.delay(200L * attempt)
            }
        }
        return ByteArray(0)
    }

    private suspend fun refreshDeadRemoteUrl(
        trackId: String,
        initialUrl: String,
        failedUrl: String,
    ): String? {
        val resolver = remoteAudioStreamResolver ?: return null
        try {
            resolver.reportDeadStream(trackId, failedUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
        val refreshed = try {
            resolver.resolveForTrack(trackId, forceRefresh = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return null
        val newUrl = refreshed.streamUrl.trim()
        if (newUrl.isEmpty() || newUrl == failedUrl) return null
        rememberRemoteStream(trackId, extractYouTubeVideoId(trackId), refreshed)
        remoteStreamMutex.withLock {
            remoteRefreshedUrls.remove(initialUrl)
            remoteRefreshedUrls[initialUrl] = newUrl
            while (remoteRefreshedUrls.size > MAX_REMOTE_STREAM_ENTRIES) {
                val oldest = remoteRefreshedUrls.entries.firstOrNull()?.key ?: break
                remoteRefreshedUrls.remove(oldest)
            }
        }
        return newUrl
    }

    private suspend fun downloadDirectRemoteAudio(
        trackId: String,
        initial: RemoteResolvedAudioStream,
    ): DownloadedTrackAudio? {
        var current = initial
        for (attempt in 1..2) {
            try {
                val response = client.get(current.streamUrl) {
                    header(HttpHeaders.UserAgent, SoundCloudClient.WEB_USER_AGENT)
                    timeout {
                        requestTimeoutMillis = 60_000
                        connectTimeoutMillis = 10_000
                        socketTimeoutMillis = 30_000
                    }
                }
                if (response.status.isSuccess()) {
                    val bytes = response.bodyAsBytes()
                    if (bytes.isNotEmpty()) {
                        return DownloadedTrackAudio(
                            result = bytes,
                            type = current.codec,
                            bitrate = current.bitrateKbps,
                            isRemoteAudioFallback = true,
                        )
                    }
                } else if (attempt == 1 && response.status.value in setOf(403, 404, 410)) {
                    val refreshedUrl = refreshDeadRemoteUrl(trackId, initial.streamUrl, current.streamUrl)
                    if (refreshedUrl != null) {
                        current = current.copy(streamUrl = refreshedUrl)
                        continue
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CoreLogger.w("MediaStreamClient", "Ошибка загрузки удалённого потока для $trackId: ${e.message}")
            }
            break
        }
        return null
    }

    private fun RemoteResolvedAudioStream.toTrackStreamMeta(): TrackStreamMeta =
        TrackStreamMeta(
            directUrl = streamUrl,
            aesKey = ByteArray(0),
            codec = codec.ifBlank { "mp3" },
            bitrate = bitrateKbps,
            totalSizeBytes = contentLength,
            isRemoteAudioFallback = true,
            resolvedCoverUrl = coverUrl?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") },
        )

    private fun extractYouTubeImageVideoId(url: String): String? {
        val marker = "/vi/"
        val idx = url.indexOf(marker)
        if (idx < 0) return null
        val start = idx + marker.length
        val end = url.indexOf('/', start).let { if (it < 0) url.length else it }
        val vid = url.substring(start, end).trim()
        return vid.takeIf { it.length in 6..20 }
    }

    private companion object {
        const val MAX_REMOTE_STREAM_ENTRIES = 256
    }
}
