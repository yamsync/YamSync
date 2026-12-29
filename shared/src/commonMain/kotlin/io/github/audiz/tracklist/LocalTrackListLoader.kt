package io.github.audiz.tracklist

import io.github.audiz.DispatcherIO
import io.github.audiz.TrackPlaySource
import io.github.audiz.TracksListOrigin
import io.github.audiz.getTracksFromLocalPaths
import io.github.audiz.local.LocalMediaManager
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FolderListing
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LastPlaybackSession
import io.github.audiz.models.LastPlaybackType
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.LocalSourceType
import io.github.audiz.player.PlaybackManager
import io.github.audiz.playlist.PlaylistManager
import io.github.audiz.scanDownloadedTracks
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

internal class LocalTrackListLoader(
    private val coordinator: TrackListCoordinator,
    private val localMediaManager: LocalMediaManager,
    private val playlistManager: PlaylistManager,
    private val playbackManager: PlaybackManager,
    private val getMusicStoragePath: () -> String,
    private val onPlayTrack: (
        trackId: String,
        trackTitle: String,
        artistName: String,
        albumId: Long?,
        isManualSelection: Boolean,
        isWave: Boolean,
        source: TrackPlaySource,
    ) -> Unit,
    private val onSetTracksListVisible: (Boolean) -> Unit,
    private val onError: (String?) -> Unit,
) {
    fun loadDownloadedTracksPlaylist(restoreTrackId: String? = null, previewOnly: Boolean = false) {
        loadLocalTracks(
            title = "Загруженная музыка",
            session = if (previewOnly) null else LastPlaybackSession(
                type = LastPlaybackType.DOWNLOADED,
                title = "Загруженная музыка",
                lastTrackId = restoreTrackId,
            ),
            previewOnly = previewOnly,
            restoreTrackId = restoreTrackId,
            loadBlock = { scanDownloadedTracks(getMusicStoragePath()) },
            onEmptyError = { "На диске не найдено аудиофайлов в папке:\n${getMusicStoragePath()}" },
            onReadError = { "Ошибка чтения файлов с диска: ${it.message}" },
            onLoaded = { tracks ->
                AppLogger.d(TAG, "Загружено с диска ${tracks.size} треков без сетевых запросов")
            },
        )
    }

    fun openLocalPlaylist(
        playlist: LocalPlaylist,
        restoreTrackId: String? = null,
        autoPlayFirst: Boolean = false,
        previewOnly: Boolean = false,
    ) {
        loadLocalTracks(
            title = playlist.title,
            session = if (previewOnly) null else LastPlaybackSession(
                type = LastPlaybackType.LOCAL_PLAYLIST,
                id = playlist.id,
                title = playlist.title,
                lastTrackId = restoreTrackId,
            ),
            previewOnly = previewOnly,
            restoreTrackId = restoreTrackId,
            autoPlayFirst = autoPlayFirst,
            setFirstTrackWhenNoRestore = true,
            loadBlock = { getTracksFromLocalPaths(playlist.trackPaths) },
            onEmptyError = {
                if (playlist.trackPaths.isEmpty()) {
                    "Плейлист '${playlist.title}' пуст."
                } else {
                    "В плейлисте '${playlist.title}' ${playlist.trackPaths.size} трек(ов), но файлы еще не скачаны на это устройство. Откройте YamSync («Синхронизация») для быстрой загрузки файлов."
                }
            },
            onReadError = { "Ошибка чтения плейлиста: ${it.message}" },
            onLoaded = { tracks ->
                AppLogger.d(TAG, "Открыт локальный плейлист '${playlist.title}' (${tracks.size} треков)")
                if (tracks.size < playlist.trackPaths.size) {
                    AppLogger.d(TAG, "Найдено ${tracks.size} из ${playlist.trackPaths.size} треков плейлиста '${playlist.title}'")
                }
            },
        )
    }

    fun openCustomSource(source: CustomMediaSource, restoreTrackId: String? = null, previewOnly: Boolean = false) {
        val isDir = source.type == LocalSourceType.FOLDER
        loadLocalTracks(
            title = source.name,
            session = if (previewOnly) null else LastPlaybackSession(
                type = LastPlaybackType.CUSTOM_SOURCE,
                sourceId = source.id,
                path = source.path,
                title = source.name,
                lastTrackId = restoreTrackId,
            ),
            previewOnly = previewOnly,
            restoreTrackId = restoreTrackId,
            queueSource = if (isDir) source else null,
            queueFolderPath = if (isDir) source.path else null,
            loadBlock = { localMediaManager.getTracksForSource(source) },
            onEmptyError = { "В источнике '${source.name}' нет доступных аудиофайлов." },
            onReadError = { "Ошибка чтения источника: ${it.message}" },
            onLoaded = { tracks ->
                AppLogger.d(TAG, "Открыт пользовательский источник '${source.name}' (${tracks.size} треков)")
            },
        )
    }

    fun browseFolder(folderPath: String, rootPath: String? = null): FolderListing =
        localMediaManager.browseFolder(folderPath, rootPath)

    fun playFolder(
        folderPath: String,
        folderName: String,
        source: CustomMediaSource? = null,
        isRecursive: Boolean = true,
    ) {
        loadLocalTracks(
            title = folderName,
            session = LastPlaybackSession(
                type = LastPlaybackType.CUSTOM_FOLDER,
                sourceId = source?.id,
                path = folderPath,
                title = folderName,
                isRecursive = isRecursive,
            ),
            previewOnly = false,
            autoPlayFirst = true,
            origin = if (source != null) TracksListOrigin.FOLDER_BROWSER else TracksListOrigin.HOME,
            browsedFolderSource = source,
            browsedFolderPath = folderPath,
            queueSource = source,
            queueFolderPath = folderPath,
            loadBlock = {
                if (isRecursive) scanDownloadedTracks(folderPath) else localMediaManager.browseFolder(folderPath).tracks
            },
            onEmptyError = { "В папке '$folderName' нет аудиофайлов." },
            onReadError = { "Ошибка чтения папки: ${it.message}" },
            onLoaded = { tracks ->
                AppLogger.i(TAG, "Запущена папка '$folderName' (рекурсивно: $isRecursive, ${tracks.size} треков)")
            },
        )
    }

    fun openFolderPlaylist(
        folderPath: String,
        folderName: String,
        source: CustomMediaSource? = null,
        restoreTrackId: String? = null,
        isRecursive: Boolean = true,
        previewOnly: Boolean = false,
        origin: TracksListOrigin = if (source != null) TracksListOrigin.FOLDER_BROWSER else TracksListOrigin.HOME,
    ) {
        loadLocalTracks(
            title = folderName,
            session = if (previewOnly) null else LastPlaybackSession(
                type = LastPlaybackType.CUSTOM_FOLDER,
                sourceId = source?.id,
                path = folderPath,
                title = folderName,
                isRecursive = isRecursive,
                lastTrackId = restoreTrackId,
            ),
            previewOnly = previewOnly,
            restoreTrackId = restoreTrackId,
            origin = origin,
            browsedFolderSource = source,
            browsedFolderPath = folderPath,
            queueSource = source,
            queueFolderPath = folderPath,
            loadBlock = {
                if (isRecursive) scanDownloadedTracks(folderPath) else localMediaManager.browseFolder(folderPath).tracks
            },
            onEmptyError = { "В папке '$folderName' нет аудиофайлов." },
            onReadError = { "Ошибка чтения папки: ${it.message}" },
            onLoaded = { tracks ->
                AppLogger.d(TAG, "Восстановлена папка '$folderName' (рекурсивно: $isRecursive, ${tracks.size} треков)")
            },
        )
    }

    fun playSingleLocalTrack(
        track: FullTrackInfo,
        folderTracks: List<FullTrackInfo> = listOf(track),
        folderName: String? = null,
        folderPath: String? = null,
        source: CustomMediaSource? = null,
    ) {
        val title = folderName?.takeIf { it.isNotBlank() } ?: track.title
        if (!folderPath.isNullOrBlank()) {
            coordinator.recordSession(
                LastPlaybackSession(
                    type = LastPlaybackType.CUSTOM_FOLDER,
                    sourceId = source?.id,
                    path = folderPath,
                    title = title,
                    isRecursive = false,
                    lastTrackId = track.id,
                    lastTrackTitle = track.title,
                    lastArtistName = track.artists.firstOrNull()?.name,
                    lastCoverUri = track.coverUri,
                )
            )
        } else if (source != null) {
            coordinator.recordSession(
                LastPlaybackSession(
                    type = LastPlaybackType.CUSTOM_SOURCE,
                    sourceId = source.id,
                    path = source.path,
                    title = source.name,
                    isRecursive = false,
                    lastTrackId = track.id,
                    lastTrackTitle = track.title,
                    lastArtistName = track.artists.firstOrNull()?.name,
                    lastCoverUri = track.coverUri,
                )
            )
        }
        coordinator.currentScreenTitle = title
        coordinator.activeBrowsedFolderSource = source
        coordinator.activeBrowsedFolderPath = folderPath
        coordinator.tracksListOrigin = if (source != null) TracksListOrigin.FOLDER_BROWSER else TracksListOrigin.HOME
        coordinator.activeQueueSource = source
        coordinator.activeQueueFolderPath = folderPath
        coordinator.activeQueueFolderName = title
        coordinator.isDownloadedTracksScreen = true
        onSetTracksListVisible(true)
        playlistManager.currentOpenUserPlaylist = null
        coordinator.resetPagination()
        val queue = if (folderTracks.contains(track)) folderTracks else (listOf(track) + folderTracks)
        coordinator.setLocalTrackList(queue)
        onPlayTrack(
            track.id,
            track.title,
            track.artists.firstOrNull()?.name ?: "Unknown Artist",
            track.albums.firstOrNull()?.id,
            true,
            false,
            TrackPlaySource.PLAY,
        )
    }

    private fun loadLocalTracks(
        title: String,
        session: LastPlaybackSession?,
        previewOnly: Boolean,
        restoreTrackId: String? = null,
        autoPlayFirst: Boolean = false,
        setFirstTrackWhenNoRestore: Boolean = false,
        origin: TracksListOrigin = TracksListOrigin.HOME,
        browsedFolderSource: CustomMediaSource? = null,
        browsedFolderPath: String? = null,
        queueSource: CustomMediaSource? = null,
        queueFolderPath: String? = null,
        loadBlock: suspend () -> List<FullTrackInfo>,
        onEmptyError: () -> String,
        onReadError: (Exception) -> String,
        onLoaded: (List<FullTrackInfo>) -> Unit,
    ) {
        if (coordinator.isLoadingNow) return
        if (session != null) coordinator.recordSession(session)

        coordinator.currentScreenTitle = title
        coordinator.isDownloadedTracksScreen = true
        onSetTracksListVisible(true)
        coordinator.tracksListOrigin = origin
        if (!previewOnly) playlistManager.currentOpenUserPlaylist = null
        coordinator.activeBrowsedFolderSource = browsedFolderSource
        coordinator.activeBrowsedFolderPath = browsedFolderPath
        coordinator.activeQueueSource = queueSource
        coordinator.activeQueueFolderPath = queueFolderPath
        coordinator.activeQueueFolderName = title

        coordinator.launchCoordinatorJob {
            coordinator.setLoadingState(true)
            onError(null)
            coordinator.resetPagination()
            try {
                val tracks = withContext(DispatcherIO) { loadBlock() }
                if (tracks.isNotEmpty()) {
                    coordinator.setLocalTrackList(tracks)
                    onLoaded(tracks)
                    if (!previewOnly) {
                        val restored = restoreTrackId?.let { rid ->
                            tracks.firstOrNull { it.id == rid || it.realId == rid }
                        }
                        when {
                            autoPlayFirst -> {
                                val target = restored ?: tracks.first()
                                onPlayTrack(
                                    target.id,
                                    target.title,
                                    target.artists.firstOrNull()?.name ?: "",
                                    target.albums.firstOrNull()?.id,
                                    true,
                                    false,
                                    TrackPlaySource.PLAY,
                                )
                            }
                            restoreTrackId != null -> {
                                val target = restored ?: tracks.firstOrNull()
                                if (target != null) playbackManager.setInitialTrack(target)
                            }
                            setFirstTrackWhenNoRestore -> {
                                tracks.firstOrNull()?.let(playbackManager::setInitialTrack)
                            }
                        }
                    }
                } else {
                    onError(onEmptyError())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = onReadError(e)
                onError(msg)
                AppLogger.e(TAG, msg)
            } finally {
                coordinator.setLoadingState(false)
            }
        }
    }

    private companion object {
        const val TAG = "TrackListCoordinator"
    }
}
