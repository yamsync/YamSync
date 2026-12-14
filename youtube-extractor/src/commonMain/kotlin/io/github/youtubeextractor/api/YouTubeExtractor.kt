package io.github.youtubeextractor.api

import io.github.youtubeextractor.innertube.FormatExtractor
import io.github.youtubeextractor.innertube.InnerTubePlayerClient
import io.github.youtubeextractor.innertube.YouTubeClientProfile
import io.github.youtubeextractor.innertube.YouTubeClientProfiles
import io.github.youtubeextractor.innertube.YouTubePlayerJsResolver
import io.github.youtubeextractor.jsc.EjsQuickJsSolver
import io.github.youtubeextractor.jsc.JsChallengeSolver
import io.github.youtubeextractor.network.createStandaloneHttpClient
import io.github.youtubeextractor.stream.YouTubeStreamDownloader
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface YouTubeExtractor {
    suspend fun extract(
        videoId: String,
        excludeClients: Set<String> = emptySet(),
    ): ExtractedVideo

    suspend fun resolveBestAudioStream(
        videoId: String,
        excludeClients: Set<String> = emptySet(),
    ): AudioStream

    suspend fun downloadRange(
        stream: AudioStream,
        startByte: Long,
        endByte: Long,
    ): ByteArray

    suspend fun downloadStream(stream: AudioStream): DownloadedAudio

    suspend fun downloadAudio(videoId: String): DownloadedAudio

    suspend fun reportClientFailure(clientName: String)

    fun close()

    companion object {
        fun create(config: YouTubeExtractorConfig = YouTubeExtractorConfig()): YouTubeExtractor =
            DefaultYouTubeExtractor(config)
    }
}

internal class DefaultYouTubeExtractor(
    private val config: YouTubeExtractorConfig,
) : YouTubeExtractor {

    private val ownHttpClient: HttpClient? = if (config.httpClientProvider == null) {
        createStandaloneHttpClient(config.proxy, config.requestTimeoutMs)
    } else {
        null
    }

    private fun getHttpClient(): HttpClient =
        config.httpClientProvider?.invoke() ?: ownHttpClient
            ?: error("HttpClient is not available")

    private val solver: JsChallengeSolver = EjsQuickJsSolver(
        scriptProvider = config.ejsScriptProvider,
        logger = config.logger,
    )
    private val playerJsResolver = YouTubePlayerJsResolver(::getHttpClient, config.logger)
    private val playerClient = InnerTubePlayerClient(::getHttpClient, config.language, config.country)
    private val formatExtractor = FormatExtractor(solver, config.logger)
    private val streamDownloader = YouTubeStreamDownloader(::getHttpClient, config.logger)

    private val stateMutex = Mutex()
    private val deprioritizedClients = LinkedHashSet<String>()

    override suspend fun extract(
        videoId: String,
        excludeClients: Set<String>,
    ): ExtractedVideo {
        val result = extractFirstPlayable(videoId, excludeClients, verifyStream = false)
        return result.video
    }

    override suspend fun resolveBestAudioStream(
        videoId: String,
        excludeClients: Set<String>,
    ): AudioStream {
        val result = extractFirstPlayable(videoId, excludeClients, verifyStream = true)
        return result.bestStream
    }

    override suspend fun downloadRange(
        stream: AudioStream,
        startByte: Long,
        endByte: Long,
    ): ByteArray {
        return try {
            streamDownloader.downloadRange(stream, startByte, endByte)
        } catch (e: YouTubeStreamDownloader.HttpRangeException) {
            throw YouTubeExtractionException("HTTP ${e.statusCode} при загрузке диапазона", e)
        }
    }

    override suspend fun downloadStream(stream: AudioStream): DownloadedAudio {
        return if (stream.protocol == StreamProtocol.HLS) {
            streamDownloader.downloadHlsAudio(stream)
        } else {
            streamDownloader.downloadHttpsAudio(stream) { null }
        }
    }

    override suspend fun downloadAudio(videoId: String): DownloadedAudio {
        val best = resolveBestAudioStream(videoId)
        return if (best.protocol == StreamProtocol.HLS) {
            streamDownloader.downloadHlsAudio(best)
        } else {
            val failedClients = LinkedHashSet<String>()
            streamDownloader.downloadHttpsAudio(best) { failed ->
                markDeprioritized(failed.clientName)
                failedClients.add(failed.clientName)
                runCatching {
                    resolveBestAudioStream(videoId, excludeClients = failedClients)
                }.getOrNull()
            }
        }
    }

    override suspend fun reportClientFailure(clientName: String) {
        if (clientName.isNotBlank()) {
            markDeprioritized(clientName)
        }
    }

    override fun close() {
        solver.close()
        ownHttpClient?.close()
    }

    private data class ExtractionOutcome(
        val video: ExtractedVideo,
        val bestStream: AudioStream,
    )

    private suspend fun extractFirstPlayable(
        videoId: String,
        excludeClients: Set<String>,
        verifyStream: Boolean,
    ): ExtractionOutcome {
        val profiles = orderedProfiles(excludeClients)
        if (profiles.isEmpty()) {
            throw YouTubeExtractionException("Нет доступных профилей клиентов YouTube")
        }

        var lastError: String? = null
        for (profile in profiles) {
            try {
                val resolvedConfig = playerJsResolver.resolveForClient(profile)
                val poToken = config.poTokenProvider?.getPoToken(
                    PoTokenRequest(
                        clientName = profile.id,
                        videoId = videoId,
                        visitorData = resolvedConfig.visitorData,
                    )
                )

                val apiResponse = playerClient.fetchPlayerResponse(
                    videoId = videoId,
                    profile = profile,
                    resolvedConfig = resolvedConfig,
                    poToken = poToken,
                )

                val details = formatExtractor.extractVideoDetails(apiResponse.root)
                val playerUrl = resolvedConfig.playerUrl
                val streams = formatExtractor.extractAudioStreams(
                    playerResponse = apiResponse.root,
                    profile = profile,
                    playerUrl = playerUrl,
                    loadPlayerCode = {
                        val url = playerUrl
                            ?: throw YouTubeExtractionException("Отсутствует playerUrl для ${profile.id}")
                        playerJsResolver.getPlayerCode(url, profile.userAgent)
                    },
                    poToken = poToken?.value,
                )

                if (streams.isEmpty()) {
                    lastError = "${profile.id}: нет доступных аудиопотоков"
                    config.logger?.log(YouTubeLogger.Level.WARN, TAG, lastError)
                    continue
                }

                val selected = pickBestStream(streams, verifyStream)
                if (selected == null) {
                    markDeprioritized(profile.id)
                    lastError = "${profile.id}: потоки недоступны при проверке"
                    config.logger?.log(YouTubeLogger.Level.WARN, TAG, lastError)
                    continue
                }

                val updatedStreams = streams.map { stream ->
                    if (stream == selected.original) selected.verified else stream
                }
                config.logger?.log(
                    YouTubeLogger.Level.INFO,
                    TAG,
                    "Извлечён поток для $videoId через ${profile.id}: codec=${selected.verified.codec}, bitrate=${selected.verified.bitrateKbps}, protocol=${selected.verified.protocol}",
                )
                return ExtractionOutcome(
                    video = ExtractedVideo(
                        videoId = videoId,
                        title = details.title,
                        durationMs = details.durationMs,
                        streams = updatedStreams,
                        loudnessDb = details.loudnessDb,
                    ),
                    bestStream = selected.verified,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = "${profile.id}: ${e.message}"
                config.logger?.log(YouTubeLogger.Level.WARN, TAG, "Ошибка профиля ${profile.id} для $videoId: ${e.message}")
            }
        }

        throw YouTubeExtractionException(
            "Не удалось извлечь аудиопоток YouTube${lastError?.let { ": $it" }.orEmpty()}"
        )
    }

    private data class SelectedPair(
        val original: AudioStream,
        val verified: AudioStream,
    )

    private suspend fun pickBestStream(
        streams: List<AudioStream>,
        verifyStream: Boolean,
    ): SelectedPair? {
        val ranked = streams.sortedWith(
            compareBy<AudioStream>(
                { if (it.protocol == StreamProtocol.HTTPS) 0 else 1 },
                { codecRank(it.codec) },
                { -(it.bitrateKbps ?: 0) },
            )
        )
        if (!verifyStream) {
            val first = ranked.firstOrNull() ?: return null
            return SelectedPair(first, first)
        }

        var httpsForbiddenForProfile = false
        for (candidate in ranked) {
            if (candidate.protocol == StreamProtocol.HTTPS) {
                if (httpsForbiddenForProfile) continue
                when (val probe = streamDownloader.probeHttpsStream(candidate)) {
                    is YouTubeStreamDownloader.ProbeResult.Ready -> {
                        if (probe.contentLengthBytes > 0L) {
                            return SelectedPair(
                                original = candidate,
                                verified = candidate.copy(contentLengthBytes = probe.contentLengthBytes),
                            )
                        }
                    }
                    YouTubeStreamDownloader.ProbeResult.Forbidden -> {
                        // Если первый HTTPS-формат профиля вернул 403, остальные adaptive-форматы того же ответа тоже заблокированы.
                        httpsForbiddenForProfile = true
                    }
                    YouTubeStreamDownloader.ProbeResult.Failed -> Unit
                }
            } else {
                val ok = runCatching {
                    val resp = getHttpClient().get(candidate.url) {
                        header(HttpHeaders.UserAgent, candidate.userAgent)
                    }
                    resp.status.isSuccess()
                }.getOrDefault(false)
                if (ok) {
                    return SelectedPair(candidate, candidate)
                }
            }
        }
        return null
    }

    private fun codecRank(codec: AudioCodec): Int {
        val idx = config.preferredCodecs.indexOf(codec)
        return if (idx >= 0) idx else config.preferredCodecs.size
    }

    private suspend fun orderedProfiles(excludeClients: Set<String>): List<YouTubeClientProfile> {
        val deprioritized = stateMutex.withLock { deprioritizedClients.toSet() }
        return YouTubeClientProfiles.resolve(config.clientOrder)
            .filterNot { it.id in excludeClients }
            .sortedBy { if (it.id in deprioritized) 1 else 0 }
    }

    private suspend fun markDeprioritized(clientName: String) {
        stateMutex.withLock {
            deprioritizedClients.add(clientName)
        }
    }

    private companion object {
        const val TAG = "YouTubeExtractor"
    }
}
