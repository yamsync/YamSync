package io.github.audiz.external.youtube

import io.github.audiz.core.CoreLogger
import io.github.audiz.external.extractYouTubeArtistId
import io.github.audiz.external.extractYouTubeBrowseId
import io.github.audiz.external.makeYouTubeArtistId
import io.github.audiz.external.makeYouTubeBrowseId
import io.github.audiz.external.makeYouTubeTrackId
import io.github.audiz.external.resolveTrackCoverUri
import io.github.audiz.models.ArtistInfo
import io.github.audiz.models.DownloadedTrackAudio
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.NewReleaseAlbum
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.SearchResults
import io.github.audiz.models.TrackArtistInfo
import io.github.audiz.models.TrackInfo
import io.github.audiz.models.TrackStreamMeta
import io.github.audiz.models.TypedResult
import io.github.audiz.models.YouTubeArtistReleasesResult
import io.github.audiz.network.ProxySettings
import io.github.audiz.network.createPlatformHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs

internal class YouTubeGatewayClient(
    private val getProxySettings: () -> ProxySettings,
    private val customHttpClient: (() -> HttpClient)? = null,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }

    @kotlin.concurrent.Volatile
    private var ownedClient: HttpClient? = null

    @kotlin.concurrent.Volatile
    private var managedAuthProvider: ManagedYouTubeGatewayAuthProvider? = null

    private sealed interface GatewayEndpointAuth {
        val baseUrl: String

        data class Manual(
            override val baseUrl: String,
            val token: String,
        ) : GatewayEndpointAuth

        data class Managed(
            val provider: ManagedYouTubeGatewayAuthProvider,
            override val baseUrl: String,
            val deviceId: String,
        ) : GatewayEndpointAuth
    }

    private data class GatewayTextResponse(
        val status: HttpStatusCode,
        val body: String,
        val baseUrl: String,
    )

    private data class GatewayBytesResponse(
        val status: HttpStatusCode,
        val bytes: ByteArray,
    )

    fun setManagedAuthProvider(provider: ManagedYouTubeGatewayAuthProvider?) {
        managedAuthProvider = provider
    }

    private fun httpClient(): HttpClient {
        customHttpClient?.let { return it() }
        return ownedClient ?: createPlatformHttpClient(proxy = null) {
            followRedirects = true
            expectSuccess = false
            install(HttpTimeout) {
                requestTimeoutMillis = 45_000
                connectTimeoutMillis = 8_000
                socketTimeoutMillis = 40_000
            }
        }.also { ownedClient = it }
    }

    fun close() {
        val prev = ownedClient
        ownedClient = null
        prev?.close()
    }

    private fun resolveEndpointAuth(): GatewayEndpointAuth? {
        val settings = getProxySettings().normalized()
        val manualBase = settings.normalizedGatewayUrl()
        if (manualBase.isNotEmpty()) {
            return GatewayEndpointAuth.Manual(
                baseUrl = manualBase,
                token = settings.youtubeGatewayToken,
            )
        }
        val provider = managedAuthProvider ?: return null
        if (!provider.isAvailable()) return null
        val managedBase = provider.apiBaseUrl().trim().trimEnd('/')
        val deviceId = provider.deviceId().trim()
        if (managedBase.isEmpty() || deviceId.isEmpty()) return null
        return GatewayEndpointAuth.Managed(
            provider = provider,
            baseUrl = managedBase,
            deviceId = deviceId,
        )
    }

    fun isConfigured(): Boolean = resolveEndpointAuth() != null

    fun isGatewayUrl(url: String): Boolean {
        val manualBase = getProxySettings().normalizedGatewayUrl()
        if (manualBase.isNotEmpty() && url.startsWith("$manualBase/api/yt/")) return true
        val managedBase = managedAuthProvider?.apiBaseUrl()?.trim()?.trimEnd('/').orEmpty()
        return managedBase.isNotEmpty() && url.startsWith("$managedBase/api/yt/")
    }

    private fun requireEndpointAuth(): GatewayEndpointAuth =
        resolveEndpointAuth() ?: throw IllegalStateException("URL YouTube Gateway не настроен")

    private fun HttpRequestBuilder.applyManualAuth(token: String) {
        if (token.isNotBlank()) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
    }

    private fun HttpRequestBuilder.applyManagedAuth(token: String, deviceId: String) {
        header(HttpHeaders.Authorization, "Bearer $token")
        header(HEADER_DEVICE_ID, deviceId)
    }

    private fun extractErrorCode(body: String): String? = runCatching {
        json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private suspend fun executeGatewayText(
        auth: GatewayEndpointAuth,
        urlBuilder: (baseUrl: String) -> String,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): GatewayTextResponse {
        val url = urlBuilder(auth.baseUrl)
        when (auth) {
            is GatewayEndpointAuth.Manual -> {
                val resp = httpClient().get(url) {
                    applyManualAuth(auth.token)
                    configure()
                }
                return GatewayTextResponse(resp.status, resp.bodyAsText(), auth.baseUrl)
            }
            is GatewayEndpointAuth.Managed -> {
                var attempt = 0
                while (attempt < 2) {
                    val token = auth.provider.getAccessToken(forceRefresh = attempt > 0)
                        ?: return GatewayTextResponse(HttpStatusCode.Unauthorized, "", auth.baseUrl)
                    val resp = httpClient().get(url) {
                        applyManagedAuth(token, auth.deviceId)
                        configure()
                    }
                    if (resp.status == HttpStatusCode.Unauthorized && attempt == 0) {
                        attempt++
                        continue
                    }
                    val body = resp.bodyAsText()
                    if (resp.status == HttpStatusCode.Forbidden) {
                        auth.provider.onAccessRejected(resp.status.value, extractErrorCode(body))
                    }
                    return GatewayTextResponse(resp.status, body, auth.baseUrl)
                }
                return GatewayTextResponse(HttpStatusCode.Unauthorized, "", auth.baseUrl)
            }
        }
    }

    private suspend fun executeGatewayBytes(
        auth: GatewayEndpointAuth,
        urlBuilder: (baseUrl: String) -> String,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): GatewayBytesResponse {
        val url = urlBuilder(auth.baseUrl)
        when (auth) {
            is GatewayEndpointAuth.Manual -> {
                val resp = httpClient().get(url) {
                    applyManualAuth(auth.token)
                    configure()
                }
                return GatewayBytesResponse(resp.status, resp.bodyAsBytes())
            }
            is GatewayEndpointAuth.Managed -> {
                var attempt = 0
                while (attempt < 2) {
                    val token = auth.provider.getAccessToken(forceRefresh = attempt > 0)
                        ?: return GatewayBytesResponse(HttpStatusCode.Unauthorized, ByteArray(0))
                    val resp = httpClient().get(url) {
                        applyManagedAuth(token, auth.deviceId)
                        configure()
                    }
                    if (resp.status == HttpStatusCode.Unauthorized && attempt == 0) {
                        attempt++
                        continue
                    }
                    val bytes = resp.bodyAsBytes()
                    if (resp.status == HttpStatusCode.Forbidden) {
                        val bodyText = runCatching { bytes.decodeToString() }.getOrDefault("")
                        auth.provider.onAccessRejected(resp.status.value, extractErrorCode(bodyText))
                    }
                    return GatewayBytesResponse(resp.status, bytes)
                }
                return GatewayBytesResponse(HttpStatusCode.Unauthorized, ByteArray(0))
            }
        }
    }

    suspend fun probeHealth(timeoutMs: Long = 3_000L): Boolean {
        val auth = resolveEndpointAuth() ?: return false
        return try {
            val ok = withTimeoutOrNull(timeoutMs) {
                val resp = executeGatewayText(auth, { base -> "$base/api/yt/health" })
                if (!resp.status.isSuccess()) return@withTimeoutOrNull false
                val obj = runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrNull()
                obj?.get("ok")?.jsonPrimitive?.booleanOrNull == true ||
                    (obj?.get("total_slots")?.jsonPrimitive?.intOrNull ?: 0) > 0
            }
            ok == true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            CoreLogger.w(TAG, "probeHealth: ${t::class.simpleName}: ${t.message}")
            false
        }
    }

    suspend fun getTrackStreamMeta(videoId: String): TrackStreamMeta {
        val cleanId = videoId.removePrefix("yt:").substringBefore(":").trim()
        val auth = requireEndpointAuth()
        val resp = executeGatewayText(auth, { base -> "$base/api/yt/meta/${cleanId.encodeURLPathPart()}" })
        if (!resp.status.isSuccess()) {
            throw IllegalStateException(formatGatewayError("meta/$cleanId", resp.status.value, resp.body))
        }
        val dto = json.decodeFromString<GatewayMetaDto>(resp.body)
        if (dto.totalSize <= 0L) {
            throw IllegalStateException("YouTube Gateway вернул нулевой размер потока для $cleanId")
        }
        val streamUrl = "${resp.baseUrl}/api/yt/stream/${cleanId.encodeURLPathPart()}"
        return TrackStreamMeta(
            directUrl = streamUrl,
            aesKey = ByteArray(0),
            codec = dto.codec.ifBlank { "aac" },
            bitrate = dto.bitrateKbps,
            totalSizeBytes = dto.totalSize,
            loudnessDb = dto.loudnessDb,
        )
    }

    suspend fun fetchStreamRange(streamUrl: String, startByte: Long, endByte: Long): ByteArray {
        val auth = resolveEndpointAuth() ?: return ByteArray(0)
        val maxAttempts = 2
        for (attempt in 1..maxAttempts) {
            try {
                val resp = executeGatewayBytes(auth, { streamUrl }) {
                    header(HttpHeaders.Range, "bytes=$startByte-$endByte")
                }
                if (resp.status.isSuccess()) {
                    val bytes = resp.bytes
                    if (resp.status == HttpStatusCode.OK && startByte > 0L) {
                        val from = startByte.toInt().coerceAtMost(bytes.size)
                        val to = (endByte + 1L).toInt().coerceIn(from, bytes.size)
                        return if (from < to) bytes.copyOfRange(from, to) else ByteArray(0)
                    }
                    if (bytes.isNotEmpty() || attempt == maxAttempts) {
                        return bytes
                    }
                } else {
                    CoreLogger.w(
                        TAG,
                        "Gateway Range HTTP ${resp.status.value} (attempt $attempt/$maxAttempts) bytes=$startByte-$endByte",
                    )
                    if (resp.status == HttpStatusCode.Gone ||
                        resp.status == HttpStatusCode.Unauthorized ||
                        resp.status == HttpStatusCode.Forbidden ||
                        resp.status == HttpStatusCode.TooManyRequests ||
                        resp.status == HttpStatusCode.Conflict
                    ) {
                        return ByteArray(0)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CoreLogger.w(
                    TAG,
                    "Gateway Range error (attempt $attempt/$maxAttempts) bytes=$startByte-$endByte: ${e.message}",
                )
                if (attempt == maxAttempts) return ByteArray(0)
            }
            if (attempt < maxAttempts) {
                delay(200L * attempt)
            }
        }
        return ByteArray(0)
    }

    suspend fun downloadTrackAudio(videoId: String): DownloadedTrackAudio {
        val meta = getTrackStreamMeta(videoId)
        val total = meta.totalSizeBytes
        val out = ByteArray(total.toInt())
        var offset = 0L
        while (offset < total) {
            val end = minOf(offset + DOWNLOAD_CHUNK_BYTES - 1L, total - 1L)
            val chunk = fetchStreamRange(meta.directUrl, offset, end)
            if (chunk.isEmpty()) {
                throw IllegalStateException("Шлюз прервал загрузку на смещении $offset / $total")
            }
            val copyLen = minOf(chunk.size, (total - offset).toInt())
            chunk.copyInto(out, destinationOffset = offset.toInt(), startIndex = 0, endIndex = copyLen)
            offset += copyLen
        }
        return DownloadedTrackAudio(
            result = out,
            type = meta.codec,
            bitrate = meta.bitrate,
            loudnessDb = meta.loudnessDb,
        )
    }

    suspend fun searchTracks(query: String, limit: Int): List<TrackInfo> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val dto = executeSearch(trimmed, mode = "tracks", limit = limit)
        return dto.tracks.take(limit).map { it.toTrackInfo() }
    }

    suspend fun searchCatalog(query: String, limit: Int): SearchResults {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return SearchResults(query = query, items = emptyList())
        val dto = executeSearch(trimmed, mode = "catalog", limit = limit)
        val items = buildList {
            for (artist in dto.artists) {
                add(
                    TypedResult(
                        type = "artist",
                        artist = ArtistInfo(
                            id = makeYouTubeArtistId(artist.browseId),
                            name = artist.name,
                            genres = listOfNotNull(artist.subtitle?.takeIf { it.isNotBlank() }),
                        ),
                    )
                )
            }
            for (coll in dto.collections) {
                add(
                    TypedResult(
                        type = "playlist",
                        playlist = PlaylistInfo(
                            uid = 0L,
                            title = coll.title,
                            description = coll.subtitle?.takeIf { it.isNotBlank() },
                            trackCount = 0,
                            playlistUuid = makeYouTubeBrowseId(coll.browseId),
                            coverUri = coll.coverUrl,
                        ),
                    )
                )
            }
            for (track in dto.tracks) {
                add(TypedResult(type = "track", track = track.toTrackInfo()))
            }
        }.take(limit)
        return SearchResults(query = trimmed, items = items)
    }

    suspend fun resolveArtistBrowseId(artistName: String): String? {
        val trimmed = artistName.trim()
        if (trimmed.isEmpty()) return null
        val dto = executeSearch(trimmed, mode = "artists", limit = 5)
        return dto.artists.firstOrNull()?.browseId?.takeIf { it.isNotBlank() }
    }

    suspend fun getRadioTracks(videoId: String, limit: Int): List<FullTrackInfo> {
        val cleanId = videoId.removePrefix("yt:").substringBefore(":").trim()
        if (cleanId.isEmpty()) return emptyList()
        val auth = requireEndpointAuth()
        val resp = executeGatewayText(auth, { base -> "$base/api/yt/radio" }) {
            parameter("videoId", cleanId)
            parameter("limit", limit)
        }
        if (!resp.status.isSuccess()) {
            throw IllegalStateException(formatGatewayError("radio", resp.status.value, resp.body))
        }
        val dto = json.decodeFromString<GatewayRadioDto>(resp.body)
        return dto.tracks.take(limit).map { it.toFullTrackInfo() }
    }

    suspend fun getArtistTracks(artistId: String): Pair<List<String>, List<FullTrackInfo>> {
        val browseId = extractYouTubeArtistId(artistId) ?: artistId.removePrefix("yt:").trim()
        if (browseId.isBlank()) return emptyList<String>() to emptyList()
        val auth = requireEndpointAuth()
        val resp = executeGatewayText(auth, { base -> "$base/api/yt/artist/${browseId.encodeURLPathPart()}/tracks" })
        if (!resp.status.isSuccess()) {
            throw IllegalStateException(formatGatewayError("artist/tracks", resp.status.value, resp.body))
        }
        val dto = json.decodeFromString<GatewayArtistTracksDto>(resp.body)
        val fullTracks = dto.tracks.map { it.toFullTrackInfo() }
        return fullTracks.map { it.id } to fullTracks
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
        val auth = requireEndpointAuth()
        val resp = executeGatewayText(auth, { base -> "$base/api/yt/artist/${cleanId.encodeURLPathPart()}/releases" }) {
            parameter("minYear", minYear)
            if (artistName.isNotBlank()) parameter("artistName", artistName)
        }
        if (!resp.status.isSuccess()) {
            throw IllegalStateException(formatGatewayError("artist/releases", resp.status.value, resp.body))
        }
        val dto = json.decodeFromString<GatewayArtistReleasesDto>(resp.body)
        val releases = dto.releases.map { rel ->
            val stableNegativeId = -(abs(rel.browseId.hashCode().toLong()).coerceAtLeast(1L))
            NewReleaseAlbum(
                id = stableNegativeId,
                title = rel.title,
                artists = rel.artists.ifEmpty { listOfNotNull(dto.artistName.takeIf { it.isNotBlank() }) },
                coverUri = rel.coverUrl,
                year = rel.year,
                type = rel.releaseType ?: "album",
                externalBrowseId = makeYouTubeBrowseId(rel.browseId),
            )
        }
        val similar = dto.similarArtists.map { it.name to it.browseId }
        return YouTubeArtistReleasesResult(
            artistBrowseId = cleanId,
            artistName = dto.artistName.ifBlank { artistName },
            releases = releases,
            similarArtists = similar,
        )
    }

    suspend fun getBrowseTracks(browseUuidOrId: String): Pair<List<String>, List<FullTrackInfo>> {
        val browseId = extractYouTubeBrowseId(browseUuidOrId) ?: browseUuidOrId.removePrefix("yt:").trim()
        if (browseId.isBlank()) return emptyList<String>() to emptyList()
        val auth = requireEndpointAuth()
        val resp = executeGatewayText(auth, { base -> "$base/api/yt/browse/${browseId.encodeURLPathPart()}" })
        if (!resp.status.isSuccess()) {
            throw IllegalStateException(formatGatewayError("browse/$browseId", resp.status.value, resp.body))
        }
        val dto = json.decodeFromString<GatewayBrowseDto>(resp.body)
        val fullTracks = dto.tracks.map { it.toFullTrackInfo() }
        return fullTracks.map { it.id } to fullTracks
    }

    suspend fun fetchImageBytes(originalUrl: String): ByteArray? {
        val auth = resolveEndpointAuth() ?: return null
        return try {
            val resp = executeGatewayBytes(auth, { base -> "$base/api/yt/image" }) {
                parameter("url", originalUrl)
                timeout {
                    requestTimeoutMillis = 22_000
                    connectTimeoutMillis = 5_000
                    socketTimeoutMillis = 15_000
                }
            }
            if (!resp.status.isSuccess()) return null
            resp.bytes.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.w(TAG, "fetchImageBytes($originalUrl): ${e.message}")
            null
        }
    }

    private suspend fun executeSearch(query: String, mode: String, limit: Int): GatewaySearchDto {
        val auth = requireEndpointAuth()
        val resp = executeGatewayText(auth, { base -> "$base/api/yt/search" }) {
            parameter("q", query)
            parameter("mode", mode)
            parameter("limit", limit)
        }
        if (!resp.status.isSuccess()) {
            throw IllegalStateException(formatGatewayError("search", resp.status.value, resp.body))
        }
        return json.decodeFromString(resp.body)
    }

    private fun formatGatewayError(endpoint: String, statusCode: Int, body: String): String {
        val serverErr = extractErrorCode(body)
        return if (serverErr != null) {
            "YouTube Gateway ($endpoint) HTTP $statusCode: $serverErr"
        } else {
            "YouTube Gateway ($endpoint) HTTP $statusCode"
        }
    }

    private fun GatewayTrackDto.toTrackInfo(): TrackInfo {
        val rawArtists = artists.map { it.name }.filter { it.isNotBlank() }
        val trustedArtist = artists.any { !it.browseId.isNullOrBlank() }
        val normalized = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = title,
            rawArtists = rawArtists,
            isTrustedArtist = trustedArtist,
            wasTopic = false,
            hasAlbum = !albumTitle.isNullOrBlank(),
        )
        val resolvedArtists = normalized.artists
            .map { TrackArtistInfo(id = 0L, name = it) }
            .ifEmpty { listOf(TrackArtistInfo(id = 0L, name = "YouTube Music")) }
        val trackId = makeYouTubeTrackId(videoId)
        return TrackInfo(
            id = trackId,
            title = normalized.title,
            durationMs = durationMs,
            artists = resolvedArtists,
            coverUri = resolveTrackCoverUri(coverUrl, trackId),
            albums = albumTitle?.takeIf { it.isNotBlank() }?.let { listOf(FullAlbumInfo(id = 0L, title = it)) }
                ?: emptyList(),
        )
    }

    private fun GatewayTrackDto.toFullTrackInfo(): FullTrackInfo {
        val track = toTrackInfo()
        return FullTrackInfo(
            id = track.id,
            title = track.title,
            durationMs = track.durationMs,
            artists = track.artists.map { FullArtistInfo(id = it.id, name = it.name) },
            albums = track.albums,
            coverUri = track.coverUri,
        )
    }

    @Serializable
    private data class GatewayMetaDto(
        @SerialName("video_id") val videoId: String = "",
        val title: String? = null,
        @SerialName("total_size") val totalSize: Long = 0L,
        @SerialName("content_type") val contentType: String = "audio/mp4",
        val codec: String = "aac",
        @SerialName("bitrate_kbps") val bitrateKbps: Int? = null,
        @SerialName("duration_ms") val durationMs: Long = 0L,
        @SerialName("loudness_db") val loudnessDb: Double? = null,
        val etag: String = "",
    )

    @Serializable
    private data class GatewayArtistRefDto(
        @SerialName("browse_id") val browseId: String? = null,
        val name: String = "",
    )

    @Serializable
    private data class GatewayTrackDto(
        @SerialName("video_id") val videoId: String = "",
        val title: String = "",
        val artists: List<GatewayArtistRefDto> = emptyList(),
        @SerialName("album_title") val albumTitle: String? = null,
        @SerialName("duration_ms") val durationMs: Long = 0L,
        val year: Int? = null,
        @SerialName("cover_url") val coverUrl: String? = null,
    )

    @Serializable
    private data class GatewayArtistDto(
        @SerialName("browse_id") val browseId: String = "",
        val name: String = "",
        val subtitle: String? = null,
        @SerialName("cover_url") val coverUrl: String? = null,
    )

    @Serializable
    private data class GatewayCollectionDto(
        @SerialName("browse_id") val browseId: String = "",
        val title: String = "",
        val subtitle: String? = null,
        @SerialName("release_type") val releaseType: String? = null,
        val year: Int? = null,
        @SerialName("cover_url") val coverUrl: String? = null,
        val artists: List<String> = emptyList(),
    )

    @Serializable
    private data class GatewaySearchDto(
        val query: String = "",
        val tracks: List<GatewayTrackDto> = emptyList(),
        val artists: List<GatewayArtistDto> = emptyList(),
        val collections: List<GatewayCollectionDto> = emptyList(),
    )

    @Serializable
    private data class GatewayRadioDto(
        @SerialName("seed_video_id") val seedVideoId: String = "",
        val tracks: List<GatewayTrackDto> = emptyList(),
    )

    @Serializable
    private data class GatewayArtistTracksDto(
        @SerialName("browse_id") val browseId: String = "",
        @SerialName("artist_name") val artistName: String? = null,
        val tracks: List<GatewayTrackDto> = emptyList(),
    )

    @Serializable
    private data class GatewayArtistReleasesDto(
        @SerialName("browse_id") val browseId: String = "",
        @SerialName("artist_name") val artistName: String = "",
        val releases: List<GatewayCollectionDto> = emptyList(),
        @SerialName("similar_artists") val similarArtists: List<GatewayArtistDto> = emptyList(),
    )

    @Serializable
    private data class GatewayBrowseDto(
        @SerialName("browse_id") val browseId: String = "",
        val title: String? = null,
        val tracks: List<GatewayTrackDto> = emptyList(),
    )

    companion object {
        private const val TAG = "YouTubeGatewayClient"
        private const val HEADER_DEVICE_ID = "X-Device-Id"
        private const val DOWNLOAD_CHUNK_BYTES = 256L * 1024L
    }
}
