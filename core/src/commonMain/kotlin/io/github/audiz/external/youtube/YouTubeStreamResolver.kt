package io.github.audiz.external.youtube

import io.github.audiz.core.CoreLogger
import io.github.audiz.models.DownloadedTrackAudio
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
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class YouTubeStreamResolver(
    private val getHttpClient: () -> HttpClient,
    private val getProxySettings: () -> ProxySettings,
    private val getVisitorData: () -> String?,
    private val onClearVisitorData: () -> Unit,
    private val notifyProxyPoolRotate: suspend (HttpClient, String) -> Boolean,
    private val onRotatePlaybackConnection: () -> Unit,
) {
    private val poTokenClient = PoTokenClient()

    private val extractor: YouTubeExtractor by lazy {
        YouTubeExtractor.create(
            YouTubeExtractorConfig(
                language = "ru",
                country = "US",
                httpClientProvider = getHttpClient,
                visitorDataProvider = getVisitorData,
                poTokenProvider = PoTokenProvider { request ->
                    val providerUrl = getProxySettings().poTokenProviderUrl
                    if (providerUrl.isBlank()) return@PoTokenProvider null
                    val res = poTokenClient.getPoToken(
                        providerBaseUrl = providerUrl,
                        contentBinding = request.visitorData ?: getVisitorData(),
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
        val loudnessDb: Double? = null,
        val durationMs: Long? = null,
    )

    private data class UrlLookupSnapshot(
        val userAgents: Map<String, String> = emptyMap(),
        val urlToVideoId: Map<String, String> = emptyMap(),
        val activeUrlByVideoId: Map<String, String> = emptyMap(),
    )

    private val stateMutex = Mutex()
    private val refreshMutex = Mutex()
    private val urlUserAgents = LinkedHashMap<String, String>()
    private val urlToVideoId = LinkedHashMap<String, String>()
    private val urlToClientName = LinkedHashMap<String, String>()
    private val activeUrlByVideoId = HashMap<String, String>()
    private val failedClientsByVideoId = HashMap<String, MutableSet<String>>()
    private val hlsAudioCache = LinkedHashMap<String, CachedHlsAudio>()
    @kotlin.concurrent.Volatile
    private var urlLookup = UrlLookupSnapshot()
    @kotlin.concurrent.Volatile
    private var pendingResetGeneration: Long = 0L
    private var appliedResetGeneration: Long = 0L

    fun onProxyChanged() {
        pendingResetGeneration++
        onClearVisitorData()
        urlLookup = UrlLookupSnapshot()
    }

    suspend fun applyPendingResetIfNeeded() {
        val target = pendingResetGeneration
        var shouldResetExtractor = false
        stateMutex.withLock {
            if (appliedResetGeneration != target) {
                urlUserAgents.clear()
                urlToVideoId.clear()
                urlToClientName.clear()
                activeUrlByVideoId.clear()
                failedClientsByVideoId.clear()
                hlsAudioCache.clear()
                onClearVisitorData()
                urlLookup = UrlLookupSnapshot()
                appliedResetGeneration = target
                shouldResetExtractor = true
            }
        }
        if (shouldResetExtractor) {
            extractor.resetClientPenalties()
        }
    }

    fun userAgentForUrl(url: String): String = urlLookup.userAgents[url] ?: DEFAULT_STREAM_USER_AGENT

    fun readHlsRange(hlsUrl: String, startByte: Long, endByte: Long): ByteArray {
        val videoId = hlsUrl.removePrefix(YouTubeMusicClient.HLS_URL_PREFIX)
        val data = hlsAudioCache[videoId]?.bytes ?: return ByteArray(0)
        val from = startByte.toInt().coerceIn(0, data.size)
        val to = (endByte + 1L).toInt().coerceIn(from, data.size)
        return if (from < to) data.copyOfRange(from, to) else ByteArray(0)
    }

    fun resolveCurrentUrl(originalUrl: String): String {
        val snap = urlLookup
        val videoId = snap.urlToVideoId[originalUrl] ?: return originalUrl
        return snap.activeUrlByVideoId[videoId] ?: originalUrl
    }

    suspend fun refreshStreamUrl(
        failedUrl: String,
        failedOffset: Long = 0L,
        allowFullReset: Boolean = false,
        onFullReset: () -> Unit = {},
    ): String? {
        applyPendingResetIfNeeded()
        val videoId = stateMutex.withLock { urlToVideoId[failedUrl] } ?: return null
        // Отдельный refreshMutex исключает deadlock с registerStream(), который берет stateMutex.
        return refreshMutex.withLock {
            val (latest, failedClient, excludedClients) = stateMutex.withLock {
                val currentLatest = activeUrlByVideoId[videoId]
                val client = urlToClientName[failedUrl]
                val failedSet = failedClientsByVideoId.getOrPut(videoId) { LinkedHashSet() }
                if (client != null) {
                    failedSet.add(client)
                }
                Triple(currentLatest, client, failedSet.toSet())
            }
            if (failedClient != null) {
                extractor.reportClientFailure(failedClient)
            }
            if (latest != null && latest != failedUrl) {
                return@withLock latest
            }
            var meta = try {
                getTrackStreamMeta(
                    videoId = videoId,
                    excludeProfiles = excludedClients,
                    minProbeOffset = failedOffset,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (meta == null) {
                // Все неисключённые профили исчерпаны: очищаем историю отказов видео, чтобы трек не залипал навсегда.
                stateMutex.withLock {
                    failedClientsByVideoId.remove(videoId)
                    activeUrlByVideoId.remove(videoId)
                    publishUrlLookupLocked()
                }
                if (allowFullReset && excludedClients.isNotEmpty()) {
                    onFullReset()
                    meta = try {
                        getTrackStreamMeta(
                            videoId = videoId,
                            excludeProfiles = emptySet(),
                            minProbeOffset = failedOffset,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            val resolved = meta ?: return@withLock null
            if (resolved.directUrl.startsWith(YouTubeMusicClient.HLS_URL_PREFIX)) {
                stateMutex.withLock {
                    activeUrlByVideoId[videoId] = resolved.directUrl
                    publishUrlLookupLocked()
                }
            }
            resolved.directUrl
        }
    }

    suspend fun getTrackStreamMeta(
        videoId: String,
        excludeProfiles: Set<String> = emptySet(),
        minProbeOffset: Long = 0L,
    ): TrackStreamMeta {
        applyPendingResetIfNeeded()
        if (excludeProfiles.isEmpty()) {
            stateMutex.withLock {
                failedClientsByVideoId.remove(videoId)
            }
        }

        hlsAudioCache[videoId]?.let { cached ->
            return TrackStreamMeta(
                directUrl = "${YouTubeMusicClient.HLS_URL_PREFIX}$videoId",
                aesKey = ByteArray(0),
                codec = cached.codec,
                bitrate = cached.bitrate,
                totalSizeBytes = cached.bytes.size.toLong(),
                loudnessDb = cached.loudnessDb,
                durationMs = cached.durationMs,
            )
        }

        val stream = try {
            extractor.resolveBestAudioStream(
                videoId = videoId,
                excludeClients = excludeProfiles,
                minProbeOffset = minProbeOffset,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            val isBlockError = "LOGIN_REQUIRED" in msg ||
                "UNPLAYABLE" in msg ||
                "потоки недоступны" in msg ||
                "403" in msg ||
                "бот" in msg.lowercase()
            if (isBlockError && notifyProxyPoolRotate(getHttpClient(), "play")) {
                onClearVisitorData()
                onRotatePlaybackConnection()
                CoreLogger.i("YouTubeMusicClient", "Повтор извлечения $videoId после ротации прокси-узла")
                try {
                    extractor.resolveBestAudioStream(
                        videoId = videoId,
                        excludeClients = excludeProfiles,
                        minProbeOffset = minProbeOffset,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (retryErr: Exception) {
                    throw Exception("Не удалось получить аудиопоток YouTube Music: ${retryErr.message}", retryErr)
                }
            } else {
                throw Exception("Не удалось получить аудиопоток YouTube Music: ${e.message}", e)
            }
        }

        if (stream.protocol == StreamProtocol.HLS) {
            val hlsAudio = extractor.downloadStream(stream)
            val cached = CachedHlsAudio(
                bytes = hlsAudio.bytes,
                codec = hlsAudio.codec.toCoreCodec(),
                bitrate = hlsAudio.bitrateKbps ?: 128,
                loudnessDb = stream.loudnessDb,
                durationMs = stream.durationMs.takeIf { it > 0L },
            )
            if (hlsAudioCache.size >= MAX_HLS_CACHE_ENTRIES) {
                val oldestKey = hlsAudioCache.keys.firstOrNull()
                if (oldestKey != null) hlsAudioCache.remove(oldestKey)
            }
            hlsAudioCache[videoId] = cached
            return TrackStreamMeta(
                directUrl = "${YouTubeMusicClient.HLS_URL_PREFIX}$videoId",
                aesKey = ByteArray(0),
                codec = cached.codec,
                bitrate = cached.bitrate,
                totalSizeBytes = cached.bytes.size.toLong(),
                loudnessDb = cached.loudnessDb,
                durationMs = cached.durationMs,
            )
        }

        registerStream(videoId, stream)
        return TrackStreamMeta(
            directUrl = stream.url,
            aesKey = ByteArray(0),
            codec = stream.codec.toCoreCodec(),
            bitrate = stream.bitrateKbps,
            totalSizeBytes = stream.contentLengthBytes,
            loudnessDb = stream.loudnessDb,
            durationMs = stream.durationMs.takeIf { it > 0L },
        )
    }

    suspend fun downloadTrackAudio(videoId: String): DownloadedTrackAudio {
        hlsAudioCache[videoId]?.let { cached ->
            return DownloadedTrackAudio(
                result = cached.bytes,
                type = cached.codec,
                bitrate = cached.bitrate,
                loudnessDb = cached.loudnessDb,
            )
        }
        val downloaded = extractor.downloadAudio(videoId)
        return DownloadedTrackAudio(
            result = downloaded.bytes,
            type = downloaded.codec.toCoreCodec(),
            bitrate = downloaded.bitrateKbps,
            loudnessDb = downloaded.stream.loudnessDb,
        )
    }

    private fun publishUrlLookupLocked() {
        urlLookup = UrlLookupSnapshot(
            userAgents = urlUserAgents.toMap(),
            urlToVideoId = urlToVideoId.toMap(),
            activeUrlByVideoId = activeUrlByVideoId.toMap(),
        )
    }

    private suspend fun registerStream(videoId: String, stream: AudioStream) {
        stateMutex.withLock {
            while (urlUserAgents.size >= MAX_TRACKED_STREAM_URLS) {
                val oldestUrl = urlUserAgents.keys.firstOrNull() ?: break
                urlUserAgents.remove(oldestUrl)
                urlToVideoId.remove(oldestUrl)
                urlToClientName.remove(oldestUrl)
            }
            urlUserAgents[stream.url] = stream.userAgent
            urlToVideoId[stream.url] = videoId
            urlToClientName[stream.url] = stream.clientName
            activeUrlByVideoId[videoId] = stream.url
            publishUrlLookupLocked()
        }
    }

    private fun AudioCodec.toCoreCodec(): String = when (this) {
        AudioCodec.AAC -> "aac"
        AudioCodec.OPUS -> "opus"
        AudioCodec.MP3 -> "mp3"
        AudioCodec.UNKNOWN -> "aac"
    }

    private companion object {
        const val MAX_TRACKED_STREAM_URLS = 64
        const val MAX_HLS_CACHE_ENTRIES = 4
        const val DEFAULT_STREAM_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
    }
}
