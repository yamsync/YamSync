package io.github.audiz.tracklist

import io.github.audiz.DispatcherIO
import io.github.audiz.TrackPlaySource
import io.github.audiz.TracksListOrigin
import io.github.audiz.api.MusicRepository
import io.github.audiz.external.isYouTubeArtistId
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.toLikedTrackEntry
import io.github.audiz.models.ChartCollection
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LastPlaybackSession
import io.github.audiz.models.LastPlaybackType
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.playlist.PlaylistManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class RemoteTrackListLoader(
    private val coordinator: TrackListCoordinator,
    private val repository: MusicRepository,
    private val playlistManager: PlaylistManager,
    private val hasActiveSearch: () -> Boolean,
    private val getLocalHistoryTracks: suspend () -> List<FullTrackInfo>,
    private val getAccessToken: () -> String,
    private val onPlayTrack: (
        trackId: String,
        trackTitle: String,
        artistName: String,
        albumId: Long?,
        isManualSelection: Boolean,
        isWave: Boolean,
        source: TrackPlaySource,
    ) -> Unit,
    private val onError: (String?) -> Unit,
) {
    fun loadArtistTracks(
        artistId: String,
        artistName: String? = null,
        restoreTrackId: String? = null,
        recordPlaybackSession: Boolean = true,
    ) {
        val title = if (!artistName.isNullOrBlank()) "Треки: $artistName" else "Треки исполнителя"
        val cacheKey = "artist_$artistId"
        if (recordPlaybackSession) {
            coordinator.recordSession(
                LastPlaybackSession(
                    type = LastPlaybackType.ARTIST,
                    artistId = artistId,
                    artistName = artistName,
                    title = title,
                    lastTrackId = restoreTrackId,
                )
            )
        }
        if (isYouTubeArtistId(artistId)) {
            coordinator.startPagination(
                title = title,
                artistId = artistId,
                artistName = artistName,
                cacheKey = cacheKey,
                restoreTrackId = restoreTrackId,
                updatePlaylistContext = recordPlaybackSession,
                fetchIdsAndTracksBlock = {
                    withContext(DispatcherIO) {
                        repository.getYouTubeArtistTracks(artistId)
                    }
                },
            )
        } else {
            coordinator.startPagination(
                title = title,
                artistId = artistId,
                artistName = artistName,
                cacheKey = cacheKey,
                restoreTrackId = restoreTrackId,
                updatePlaylistContext = recordPlaybackSession,
            ) {
                withContext(DispatcherIO) {
                    repository.getTrackIds(artistId).result
                }
            }
        }
    }

    fun loadPlaylist(
        playlist: PlaylistInfo,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null,
        openScreen: Boolean = true,
        onTracksLoaded: (() -> Unit)? = null,
    ) {
        val title = playlist.title.ifBlank { "Плейлист" }
        val isUserPlaylist = playlistManager.userPlaylists.any { it.kind == playlist.kind }
        val kind = playlist.kind
        val uuid = playlist.playlistUuid
        val cacheKey = when {
            kind != null && kind > 0L && playlist.uid > 0L -> "playlist_${playlist.uid}_$kind"
            !uuid.isNullOrBlank() -> "playlist_$uuid"
            else -> "playlist_${playlist.title}"
        }
        coordinator.recordSession(
            LastPlaybackSession(
                type = LastPlaybackType.YANDEX_USER_PLAYLIST,
                uid = playlist.uid,
                kind = playlist.kind,
                title = title,
                uuid = playlist.playlistUuid,
                lastTrackId = restoreTrackId,
            )
        )
        coordinator.startPagination(
            title = title,
            cacheKey = cacheKey,
            origin = origin,
            userPlaylist = if (isUserPlaylist) playlist else null,
            restoreTrackId = restoreTrackId,
            openScreen = openScreen,
            onTracksLoaded = onTracksLoaded,
            fetchIdsAndTracksBlock = {
                withContext(DispatcherIO) {
                    when {
                        kind != null && kind > 0L && playlist.uid > 0L ->
                            repository.getPlaylistWithTracksByUidKind(playlist.uid, kind)
                        !uuid.isNullOrBlank() -> try {
                            repository.getPlaylistWithTracksByUuid(uuid)
                        } catch (e: Throwable) {
                            if (e is CancellationException) throw e
                            repository.getPlaylistWithTracksByUidKind(playlist.uid, playlist.kind ?: 0L)
                        }
                        else -> repository.getPlaylistWithTracksByUidKind(playlist.uid, kind ?: 0L)
                    }
                }
            },
        )
    }

    fun loadAlbumTracks(
        albumId: Long,
        albumTitle: String,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null,
    ) {
        val title = if (albumTitle.isNotBlank()) "Альбом: $albumTitle" else "Альбом"
        val cacheKey = "album_$albumId"
        coordinator.recordSession(
            LastPlaybackSession(
                type = LastPlaybackType.ALBUM,
                albumId = albumId,
                title = albumTitle,
                lastTrackId = restoreTrackId,
            )
        )
        coordinator.startPagination(
            title = title,
            cacheKey = cacheKey,
            restoreTrackId = restoreTrackId,
            origin = origin ?: if (hasActiveSearch()) TracksListOrigin.SEARCH else TracksListOrigin.HOME,
            fetchIdsAndTracksBlock = {
                withContext(DispatcherIO) {
                    repository.getAlbumWithTracks(albumId)
                }
            },
        )
    }

    fun loadChart(
        chartId: String,
        chartTitle: String? = null,
        preloadedChart: ChartCollection? = null,
        origin: TracksListOrigin? = null,
        restoreTrackId: String? = null,
        openScreen: Boolean = true,
        onTracksLoaded: (() -> Unit)? = null,
    ) {
        val resolvedChartId = chartId.ifBlank { "russia" }
        val title = chartTitle?.takeIf { it.isNotBlank() } ?: preloadedChart?.title ?: "Чарт"
        val cacheKey = "chart_$resolvedChartId"
        val initialPositions = preloadedChart?.tracks.orEmpty().mapNotNull { entry ->
            entry.chart?.let { entry.track.id to it }
        }.toMap()
        coordinator.recordSession(
            LastPlaybackSession(
                type = LastPlaybackType.YANDEX_CHART,
                chartId = resolvedChartId,
                title = title,
                lastTrackId = restoreTrackId,
            )
        )
        coordinator.startPagination(
            title = title,
            cacheKey = cacheKey,
            origin = origin,
            restoreTrackId = restoreTrackId,
            openScreen = openScreen,
            initialChartPositions = initialPositions,
            onTracksLoaded = onTracksLoaded,
            fetchIdsAndTracksBlock = {
                val resolvedChart = withContext(DispatcherIO) {
                    if (preloadedChart != null && preloadedChart.tracks.size >= 15 && restoreTrackId == null) {
                        preloadedChart
                    } else {
                        repository.getChart(resolvedChartId) ?: preloadedChart
                    }
                }
                if (resolvedChart != null && resolvedChart.tracks.isNotEmpty()) {
                    val positions = resolvedChart.tracks.mapNotNull { entry ->
                        entry.chart?.let { entry.track.id to it }
                    }.toMap()
                    withContext(Dispatchers.Main.immediate) {
                        coordinator.updateChartTrackPositions(positions)
                    }
                    val richTracks = resolvedChart.tracks.map { it.track }
                    Pair(richTracks.map { it.id }, richTracks)
                } else {
                    val uuid = resolvedChart?.playlistUuid ?: preloadedChart?.playlistUuid.orEmpty()
                    val uid = resolvedChart?.uid ?: preloadedChart?.uid ?: 0L
                    val kind = resolvedChart?.kind ?: preloadedChart?.kind ?: 0L
                    when {
                        uuid.isNotBlank() -> withContext(DispatcherIO) { repository.getPlaylistWithTracksByUuid(uuid) }
                        uid > 0L && kind > 0L -> withContext(DispatcherIO) { repository.getPlaylistWithTracksByUidKind(uid, kind) }
                        else -> throw IllegalStateException("Чарт '$title' временно недоступен")
                    }
                }
            },
        )
    }

    fun loadPlaylistTracks(
        uid: Long,
        kind: Long,
        playlistTitle: String? = null,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null,
    ) {
        val title = if (!playlistTitle.isNullOrBlank()) playlistTitle else "Треки плейлиста"
        val cacheKey = "playlist_${uid}_$kind"
        coordinator.recordSession(
            LastPlaybackSession(
                type = LastPlaybackType.YANDEX_USER_PLAYLIST,
                uid = uid,
                kind = kind,
                title = title,
                lastTrackId = restoreTrackId,
            )
        )
        coordinator.startPagination(
            title = title,
            cacheKey = cacheKey,
            origin = origin,
            restoreTrackId = restoreTrackId,
            fetchIdsAndTracksBlock = {
                withContext(DispatcherIO) {
                    repository.getPlaylistWithTracksByUidKind(uid, kind)
                }
            },
        )
    }

    fun loadPlaylistByUuid(
        uuid: String,
        playlistTitle: String? = null,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null,
    ) {
        val title = playlistTitle ?: "Плейлист"
        val cacheKey = "playlist_$uuid"
        coordinator.recordSession(
            LastPlaybackSession(
                type = LastPlaybackType.YANDEX_UUID,
                uuid = uuid,
                title = title,
                lastTrackId = restoreTrackId,
            )
        )
        coordinator.startPagination(
            title = title,
            cacheKey = cacheKey,
            origin = origin,
            restoreTrackId = restoreTrackId,
            fetchIdsAndTracksBlock = {
                withContext(DispatcherIO) {
                    repository.getPlaylistWithTracksByUuid(uuid)
                }
            },
        )
    }

    fun loadLikesPlaylist(restoreTrackId: String? = null) {
        coordinator.recordSession(
            LastPlaybackSession(
                type = LastPlaybackType.YANDEX_LIKES,
                title = "Мне нравится",
                lastTrackId = restoreTrackId,
            )
        )
        coordinator.startPagination(
            title = "Мне нравится",
            cacheKey = "likes",
            restoreTrackId = restoreTrackId,
            fetchIdsAndTracksBlock = {
                playlistManager.awaitLikedStoreLoaded()
                val (yandexIds, yandexTracks) = try {
                    withContext(DispatcherIO) {
                        val uuid = repository.getLikesPlaylistUuid()
                        if (uuid.isBlank()) {
                            emptyList<String>() to emptyList()
                        } else {
                            repository.getPlaylistWithTracksByUuid(uuid)
                        }
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    emptyList<String>() to emptyList()
                }

                if (yandexTracks.isNotEmpty()) {
                    playlistManager.likedTracksStore.mergeSyncedEntries(yandexTracks.map { it.toLikedTrackEntry() })
                }

                val yandexLookup = yandexTracks.mapTo(HashSet()) { it.toLikedTrackEntry().key }
                val yandexIdLookup = yandexIds.mapTo(HashSet()) { normalizeCanonicalTrackId(it) }
                val localAndExternalTracks = withContext(DispatcherIO) {
                    playlistManager.getLikedTracksForList().filter { track ->
                        val entryKey = track.toLikedTrackEntry().key
                        val normId = normalizeCanonicalTrackId(track.id)
                        entryKey !in yandexLookup && normId !in yandexIdLookup
                    }
                }
                val mergedTracks = localAndExternalTracks + yandexTracks
                val mergedIds = if (yandexTracks.isNotEmpty() || localAndExternalTracks.isNotEmpty()) {
                    mergedTracks.map { it.id }
                } else {
                    yandexIds
                }
                mergedIds to mergedTracks
            },
        )
    }

    fun loadHistory(restoreTrackId: String? = null) {
        coordinator.recordSession(
            LastPlaybackSession(
                type = LastPlaybackType.YANDEX_HISTORY,
                title = "История прослушиваний",
                lastTrackId = restoreTrackId,
            )
        )
        coordinator.startPagination(
            title = "История прослушиваний",
            cacheKey = "history",
            restoreTrackId = restoreTrackId,
            fetchIdsAndTracksBlock = {
                val localTracks = getLocalHistoryTracks()
                val yandexIds = if (getAccessToken().isNotBlank()) {
                    try {
                        withContext(DispatcherIO) {
                            repository.getHistoryTrackIds()
                        }
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        emptyList()
                    }
                } else {
                    emptyList()
                }
                val localIdSet = localTracks.mapTo(HashSet(localTracks.size * 2)) { normalizeCanonicalTrackId(it.id) }
                val extraYandexIds = yandexIds.filter { normalizeCanonicalTrackId(it) !in localIdSet }
                val mergedIds = localTracks.map { it.id } + extraYandexIds
                val initialYandexCount = (coordinator.pageChunkSize - localTracks.size).coerceAtLeast(0)
                val initialYandexTracks = if (initialYandexCount > 0 && extraYandexIds.isNotEmpty()) {
                    try {
                        withContext(DispatcherIO) {
                            repository.getTracksDetails(extraYandexIds.take(initialYandexCount)).result
                        }
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        emptyList()
                    }
                } else {
                    emptyList()
                }
                mergedIds to (localTracks + initialYandexTracks)
            },
        )
    }

    fun playTrackByExternalId(trackId: String) {
        coordinator.launchCoordinatorJob {
            try {
                val response = withContext(DispatcherIO) {
                    repository.getTracksDetails(listOf(trackId))
                }
                val trackInfo = response.result.firstOrNull()
                if (trackInfo != null) {
                    coordinator.prependTrackIfMissing(trackInfo)
                    val artistName = trackInfo.artists.firstOrNull()?.name ?: "Unknown Artist"
                    val albumId = trackInfo.albums.firstOrNull()?.id
                    onPlayTrack(
                        trackInfo.id,
                        trackInfo.title,
                        artistName,
                        albumId,
                        true,
                        false,
                        TrackPlaySource.PLAY,
                    )
                } else {
                    onError("Трек не найден: $trackId")
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                onError("Не удалось загрузить трек: ${e.message}")
            }
        }
    }
}
