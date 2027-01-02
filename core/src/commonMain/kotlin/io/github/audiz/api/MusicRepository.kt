package io.github.audiz.api

import io.github.audiz.external.RemoteAudioStreamResolver
import io.github.audiz.external.censor.TrackOverrideProvider
import io.github.audiz.external.censor.applyTrackOverride
import io.github.audiz.external.isYouTubeArtistId
import io.github.audiz.external.isYouTubeBrowseId
import io.github.audiz.external.soundcloud.SoundCloudClient
import io.github.audiz.external.youtube.ManagedYouTubeGatewayAuthProvider
import io.github.audiz.external.youtube.YouTubeMusicClient
import io.github.audiz.models.*
import io.github.audiz.network.ExternalHttpClientHolder
import io.github.audiz.network.ProxySettings

class MusicRepository(
    val context: ApiSessionContext = ApiSessionContext(),
    val externalHttpClientHolder: ExternalHttpClientHolder = ExternalHttpClientHolder(),
    val youTubeMusicClient: YouTubeMusicClient = YouTubeMusicClient(
        getHttpClient = { externalHttpClientHolder.client },
        getProxySettings = { externalHttpClientHolder.currentProxy },
        onRotatePlaybackConnection = { externalHttpClientHolder.resetClient() },
    ),
    val soundCloudClient: SoundCloudClient = SoundCloudClient { externalHttpClientHolder.client },
    val searchClient: SearchClient = SearchClient(context),
    val playlistsClient: PlaylistsClient = PlaylistsClient(context, searchClient),
    val mediaStreamClient: MediaStreamClient = MediaStreamClient(
        context = context,
        getExternalClient = { externalHttpClientHolder.client },
        youTubeClient = youTubeMusicClient,
        soundCloudClient = soundCloudClient,
    ),
    val ynisonService: YnisonService = YnisonService { context.client },
    val waveClient: WaveClient = WaveClient(context, ynisonService),
    val lyricsClient: LyricsClient = LyricsClient(context),
    val trackInfoClient: TrackInfoClient = TrackInfoClient(context) { text ->
        lyricsClient.translateText(text, targetLang = "ru")
    },
) {
    @kotlin.concurrent.Volatile
    private var trackOverrideProvider: TrackOverrideProvider? = null

    fun updateProxy(settings: ProxySettings) {
        externalHttpClientHolder.updateProxy(settings)
        context.updateProxy(settings)
        youTubeMusicClient.onProxyChanged()
    }

    fun updateExternalSources(youtubeEnabled: Boolean, soundCloudEnabled: Boolean) {
        mediaStreamClient.updateExternalSources(youtubeEnabled, soundCloudEnabled)
    }

    fun setManagedYouTubeGatewayAuthProvider(provider: ManagedYouTubeGatewayAuthProvider?) {
        youTubeMusicClient.setManagedGatewayAuthProvider(provider)
    }

    fun setRemoteAudioStreamResolver(resolver: RemoteAudioStreamResolver?) {
        mediaStreamClient.setRemoteAudioStreamResolver(resolver)
    }

    fun updateTrackOverrideProvider(provider: TrackOverrideProvider?) {
        trackOverrideProvider = provider
        mediaStreamClient.updateTrackOverrideProvider(provider)
    }

    fun hasTrackOverride(trackId: String): Boolean =
        mediaStreamClient.hasTrackOverride(trackId)

    fun isImageUrlAllowed(url: String): Boolean =
        mediaStreamClient.isImageUrlAllowed(url)

    fun resetExternalSession() {
        externalHttpClientHolder.resetClient()
        youTubeMusicClient.onProxyChanged()
    }

    suspend fun searchYouTubeTracks(query: String, limit: Int = 25): List<TrackInfo> =
        youTubeMusicClient.searchTracks(query, limit)

    suspend fun searchYouTubeCatalog(query: String, limit: Int = 35): SearchResults =
        youTubeMusicClient.searchCatalog(query, limit)

    suspend fun getYouTubeArtistTracks(artistId: String): Pair<List<String>, List<FullTrackInfo>> =
        youTubeMusicClient.getArtistTracks(artistId)

    suspend fun getYouTubeRadioTracks(videoId: String, limit: Int = 25): List<FullTrackInfo> =
        youTubeMusicClient.getRadioTracks(videoId, limit)

    suspend fun searchSoundCloudTracks(query: String, limit: Int = 25): List<TrackInfo> =
        soundCloudClient.searchTracks(query, limit)

    fun getAccessToken(): String = context.accessToken

    fun getSessionToken(): String = context.accessToken

    fun updateAccessToken(newToken: String) {
        context.updateAccessToken(newToken)
    }

    fun updateSessionCookie(newCookie: String) {
        updateAccessToken(newCookie)
    }

    suspend fun getUserId(): String? = context.getUserId()

    suspend fun getAccountUid(): String? = context.getAccountUid()

    suspend fun getAccountPlusInfo(): PlusStatus = context.getAccountPlusInfo()

    suspend fun getLikedArtistsWithMeta(): List<YandexLikedArtist> = playlistsClient.getLikedArtistsWithMeta()

    suspend fun getLikedArtists(): List<FullArtistInfo> = playlistsClient.getLikedArtists()

    suspend fun getLikedArtistIds(): Set<Long> = playlistsClient.getLikedArtistIds()

    suspend fun getLikedAlbums(): List<YandexLikedAlbum> = playlistsClient.getLikedAlbums()

    suspend fun getDislikedArtists(): List<FullArtistInfo> = playlistsClient.getDislikedArtists()

    suspend fun likeTrack(trackIdWithAlbum: String): Boolean =
        playlistsClient.likeTrack(trackIdWithAlbum)

    suspend fun unlikeTrack(trackIdWithAlbum: String): Boolean =
        playlistsClient.unlikeTrack(trackIdWithAlbum)

    suspend fun dislikeTrack(trackIdWithAlbum: String): Boolean =
        playlistsClient.dislikeTrack(trackIdWithAlbum)

    suspend fun undislikeTrack(trackIdWithAlbum: String): Boolean =
        playlistsClient.undislikeTrack(trackIdWithAlbum)

    suspend fun searchInstant(query: String): SearchResults =
        searchClient.searchInstant(query).applyOverrides()

    suspend fun searchYandexTracks(query: String, pageSize: Int = 12): SearchResults =
        searchClient.searchInstant(query, pageSize = pageSize, types = "track").applyOverrides()

    suspend fun searchSuggestions(query: String): SearchResults =
        searchClient.searchInstant(query, pageSize = 6, types = "artist,track").applyOverrides()

    suspend fun getTrackIds(artistId: String): YandexArtistTrackIdsResponse =
        searchClient.getTrackIds(artistId)

    suspend fun getArtistAlbums(
        artistId: String,
        page: Int = 0,
        pageSize: Int = 50,
        sortBy: String = "year",
    ): ArtistAlbumsPage = if (isYouTubeArtistId(artistId)) {
        val result = youTubeMusicClient.getArtistReleases(
            artistBrowseId = artistId,
            artistName = "",
            minYear = 0,
        )
        val mapped = result.releases.map { r ->
            ArtistAlbumInfo(
                id = r.id,
                externalBrowseId = r.externalBrowseId,
                title = r.title,
                year = r.year,
                trackCount = r.trackCount,
                coverUri = r.coverUri,
                type = r.type,
                artists = r.artists,
            )
        }
        ArtistAlbumsPage(
            albums = mapped,
            total = mapped.size,
            page = 0,
            perPage = mapped.size,
        )
    } else {
        searchClient.getArtistAlbums(artistId, page = page, pageSize = pageSize, sortBy = sortBy)
    }

    suspend fun getTracksDetails(trackIds: List<String>): YandexTracksDetailsResponse =
        searchClient.getTracksDetails(trackIds).let { response ->
            val provider = activeOverrideProvider() ?: return@let response
            response.copy(result = response.result.map { it.applyTrackOverride(provider) })
        }

    suspend fun getLikesPlaylistUuid(): String =
        playlistsClient.getLikesPlaylistUuid()

    suspend fun getPlaylistWithTracksByUuid(uuid: String): Pair<List<String>, List<FullTrackInfo>> =
        if (isYouTubeBrowseId(uuid)) {
            youTubeMusicClient.getBrowseTracks(uuid)
        } else {
            playlistsClient.getPlaylistWithTracksByUuid(uuid).applyOverrides()
        }

    suspend fun getPlaylistTrackIdsByUuid(uuid: String): List<String> =
        playlistsClient.getPlaylistTrackIdsByUuid(uuid)

    suspend fun getPlaylistWithTracksByUidKind(uid: Long, kind: Long): Pair<List<String>, List<FullTrackInfo>> =
        playlistsClient.getPlaylistWithTracksByUidKind(uid, kind).applyOverrides()

    suspend fun getAlbumWithTracks(albumId: Long): Pair<List<String>, List<FullTrackInfo>> =
        playlistsClient.getAlbumWithTracks(albumId).applyOverrides()

    suspend fun getPlaylistTrackIds(uid: Long, kind: Long): List<String> =
        playlistsClient.getPlaylistTrackIds(uid, kind)

    suspend fun getPersonalPlaylists(): List<PersonalPlaylistItemData> =
        playlistsClient.getPersonalPlaylists()

    suspend fun getEditorialShowcase(): EditorialShowcaseData =
        playlistsClient.getEditorialShowcase().let { showcase ->
            val provider = activeOverrideProvider() ?: return@let showcase
            showcase.copy(charts = showcase.charts.map { it.applyOverrides(provider) })
        }

    suspend fun probeYouTubeReachable(timeoutMs: Long = 3_000L): Boolean =
        youTubeMusicClient.probeReachable(timeoutMs)

    suspend fun resolveYouTubeArtistBrowseId(artistName: String): String? =
        youTubeMusicClient.resolveArtistBrowseId(artistName)

    suspend fun getYouTubeArtistReleases(
        artistBrowseId: String,
        artistName: String,
        minYear: Int,
    ): YouTubeArtistReleasesResult =
        youTubeMusicClient.getArtistReleases(artistBrowseId, artistName, minYear)

    suspend fun getChart(chartId: String = "russia"): ChartCollection? =
        playlistsClient.getChart(chartId)?.let { chart ->
            val provider = activeOverrideProvider() ?: return@let chart
            chart.applyOverrides(provider)
        }

    suspend fun getUserPlaylists(): List<PlaylistInfo> =
        playlistsClient.getUserPlaylists()

    suspend fun getPlaylistDetails(uid: Long, kind: Long): YandexPlaylistDetails? =
        playlistsClient.getPlaylistDetails(uid, kind)

    suspend fun addTrackToPlaylist(kind: Long, trackId: String, albumId: Long? = null): Boolean =
        playlistsClient.addTrackToPlaylist(kind, trackId, albumId)

    suspend fun removeTrackFromPlaylist(kind: Long, trackId: String): Boolean =
        playlistsClient.removeTrackFromPlaylist(kind, trackId)

    suspend fun createPlaylist(title: String, visibility: String = "public"): PlaylistInfo? =
        playlistsClient.createPlaylist(title, visibility)

    suspend fun renamePlaylist(kind: Long, newTitle: String, uid: Long? = null): PlaylistInfo? =
        playlistsClient.renamePlaylist(kind, newTitle, uid)

    suspend fun getHistoryTrackIds(): List<String> =
        playlistsClient.getHistoryTrackIds()

    suspend fun getRecentHistoryTracks(limit: Int = 25): List<FullTrackInfo> =
        playlistsClient.getRecentHistoryTracks(limit)

    suspend fun getLatestHistoryCoverUri(): String? {
        val (inlineCover, firstTrackId) = playlistsClient.getLatestHistoryPreview()
        if (!inlineCover.isNullOrBlank()) return inlineCover
        if (firstTrackId.isNullOrBlank()) return null
        val details = getTracksDetails(listOf(firstTrackId))
        val track = details.result?.firstOrNull() ?: return null
        return track.coverUri?.takeIf { it.isNotBlank() }
    }

    suspend fun downloadTrackAudio(
        trackId: String,
        quality: String = "1",
        customTimestamp: String? = null
    ): DownloadedTrackAudio =
        mediaStreamClient.downloadTrackAudio(trackId, quality, customTimestamp)

    suspend fun getBatchTrackDownloadInfo(
        trackIds: List<String>,
        quality: String = "1",
        customTimestamp: String? = null
    ): Map<String, BatchTrackDownloadInfo> =
        mediaStreamClient.getBatchTrackDownloadInfo(trackIds, quality, customTimestamp)

    suspend fun downloadTrackAudioFromInfo(info: BatchTrackDownloadInfo): DownloadedTrackAudio =
        mediaStreamClient.downloadTrackAudioFromInfo(info)

    suspend fun getTrackStreamMeta(
        trackId: String,
        quality: String = "1",
        customTimestamp: String? = null
    ): TrackStreamMeta =
        mediaStreamClient.getTrackStreamMeta(trackId, quality, customTimestamp)

    suspend fun fetchEncryptedRange(directUrl: String, startByte: Long, endByte: Long): ByteArray =
        mediaStreamClient.fetchEncryptedRange(directUrl, startByte, endByte)

    suspend fun fetchImageBytes(url: String): ByteArray? =
        mediaStreamClient.fetchImageBytes(url)

    suspend fun fetchYnisonWaveSessionId(): String? =
        waveClient.fetchYnisonWaveSessionId()

    suspend fun getWavePersonalCatalog(): WavePersonalCatalog =
        waveClient.getWavePersonalCatalog()

    val lastYnisonHost: String? get() = waveClient.lastYnisonHost

    val lastYnisonError: String? get() = waveClient.lastYnisonError

    suspend fun cloneRotorSessionRaw(waveSessionId: String): String =
        waveClient.cloneRotorSessionRaw(waveSessionId)

    fun parseRotorResponse(jsonStr: String): RotorSessionResponse =
        waveClient.parseRotorResponse(jsonStr).applyOverrides()

    suspend fun cloneRotorSession(waveSessionId: String): RotorSessionResponse =
        waveClient.cloneRotorSession(waveSessionId).applyOverrides()

    suspend fun createRotorSessionRaw(seeds: List<String>): String =
        waveClient.createRotorSessionRaw(seeds)

    suspend fun createRotorSession(seeds: List<String>): RotorSessionResponse =
        waveClient.createRotorSession(seeds).applyOverrides()

    suspend fun getRotorNextTracks(
        radioSessionId: String,
        feedbacks: List<RotorFeedbackItem>,
        remainingQueue: List<String> = emptyList()
    ): RotorSessionResponse =
        waveClient.getRotorNextTracks(radioSessionId, feedbacks, remainingQueue).applyOverrides()

    suspend fun getRotorNextTracks(
        radioSessionId: String,
        batchId: String,
        currentTrackIdWithAlbum: String,
        playedSeconds: Double,
        remainingQueue: List<String> = emptyList(),
        eventType: String = "skip"
    ): RotorSessionResponse =
        waveClient.getRotorNextTracks(
            radioSessionId = radioSessionId,
            batchId = batchId,
            currentTrackIdWithAlbum = currentTrackIdWithAlbum,
            playedSeconds = playedSeconds,
            remainingQueue = remainingQueue,
            eventType = eventType
        ).applyOverrides()

    suspend fun getRotorNextTracksRaw(
        radioSessionId: String,
        feedbacks: List<RotorFeedbackItem>,
        remainingQueue: List<String> = emptyList()
    ): String =
        waveClient.getRotorNextTracksRaw(radioSessionId, feedbacks, remainingQueue)

    suspend fun sendRotorFeedbackTrackStarted(
        radioSessionId: String,
        batchId: String,
        trackIdWithAlbum: String,
        timestamp: String = currentIsoUtcTimestamp()
    ): Boolean =
        waveClient.sendRotorFeedbackTrackStarted(radioSessionId, batchId, trackIdWithAlbum, timestamp)

    suspend fun sendPlayReport(
        trackId: String,
        albumId: String,
        radioSessionId: String,
        batchId: String,
        totalPlayedSeconds: Double,
        endPositionSeconds: Double,
        trackLengthSeconds: Double,
        startTimestamp: String,
        endTimestamp: String = currentIsoUtcTimestamp(),
        changeReason: String = "finish",
        playId: String = generatePlayUuid()
    ): Boolean =
        waveClient.sendPlayReport(
            trackId = trackId,
            albumId = albumId,
            radioSessionId = radioSessionId,
            batchId = batchId,
            totalPlayedSeconds = totalPlayedSeconds,
            endPositionSeconds = endPositionSeconds,
            trackLengthSeconds = trackLengthSeconds,
            startTimestamp = startTimestamp,
            endTimestamp = endTimestamp,
            changeReason = changeReason,
            playId = playId
        )

    suspend fun fetchTrackLyrics(
        yandexTrackId: String?,
        title: String,
        artist: String,
        album: String? = null,
        durationMs: Long = 0L,
    ): TrackLyrics? = lyricsClient.fetchOnlineLyrics(
        yandexTrackId = yandexTrackId,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
    )

    suspend fun fetchTrackLyricsVariants(
        yandexTrackId: String?,
        title: String,
        artist: String,
        album: String? = null,
        durationMs: Long = 0L,
    ): List<TrackLyrics> = lyricsClient.fetchOnlineLyricsVariants(
        yandexTrackId = yandexTrackId,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
    )

    suspend fun translateLyrics(
        lyrics: TrackLyrics,
        artist: String = "",
        title: String = "",
        targetLang: String = "ru",
    ): TrackLyrics? = lyricsClient.translateLyrics(lyrics, artist = artist, title = title, targetLang = targetLang)

    suspend fun fetchTrackExtendedInfo(
        yandexTrackId: String?,
        title: String,
        artistName: String,
        artists: List<FullArtistInfo>,
        coverUri: String?,
        durationMs: Long,
        bitrate: Int?,
        localFilePath: String?,
        playlists: List<String>,
        allowTranslation: Boolean = true,
    ): TrackExtendedInfo = trackInfoClient.fetchTrackExtendedInfo(
        yandexTrackId = yandexTrackId,
        title = title,
        artistName = artistName,
        artists = artists,
        coverUri = coverUri,
        durationMs = durationMs,
        bitrate = bitrate,
        localFilePath = localFilePath,
        playlists = playlists,
        allowTranslation = allowTranslation,
    )

    private fun activeOverrideProvider(): TrackOverrideProvider? =
        trackOverrideProvider?.takeIf { it.isEnabled }

    private fun SearchResults.applyOverrides(): SearchResults {
        val provider = activeOverrideProvider() ?: return this
        return copy(items = items.map { item ->
            val track = item.track
            if (track == null) item else item.copy(track = track.applyTrackOverride(provider))
        })
    }

    private fun Pair<List<String>, List<FullTrackInfo>>.applyOverrides(): Pair<List<String>, List<FullTrackInfo>> {
        val provider = activeOverrideProvider() ?: return this
        return first to second.map { it.applyTrackOverride(provider) }
    }

    private fun ChartCollection.applyOverrides(provider: TrackOverrideProvider): ChartCollection =
        copy(tracks = tracks.map { entry -> entry.copy(track = entry.track.applyTrackOverride(provider)) })

    private fun RotorSessionResponse.applyOverrides(): RotorSessionResponse {
        val provider = activeOverrideProvider() ?: return this
        return copy(sequence = sequence.map { item ->
            val track = item.track
            if (track == null) item else item.copy(track = track.applyTrackOverride(provider))
        })
    }
}
