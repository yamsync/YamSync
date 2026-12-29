package io.github.audiz.tracklist

import io.github.audiz.DispatcherIO
import io.github.audiz.loadLocalPlaylists
import io.github.audiz.local.LocalMediaManager
import io.github.audiz.models.LastPlaybackSession
import io.github.audiz.models.LastPlaybackType
import io.github.audiz.playlist.PlaylistManager
import kotlinx.coroutines.withContext

internal class TrackListSessionRestorer(
    private val coordinator: TrackListCoordinator,
    private val playlistManager: PlaylistManager,
    private val localMediaManager: LocalMediaManager,
    private val getMusicStoragePath: () -> String,
    private val onSetTracksListVisible: (Boolean) -> Unit,
) {
    fun restorePlaylistSession(session: LastPlaybackSession, wasTracksListVisible: Boolean = true) {
        when (session.type) {
            LastPlaybackType.DOWNLOADED -> {
                coordinator.loadDownloadedTracksPlaylist(restoreTrackId = session.lastTrackId)
                if (!wasTracksListVisible) onSetTracksListVisible(false)
            }
            LastPlaybackType.LOCAL_PLAYLIST -> {
                coordinator.launchCoordinatorJob {
                    if (playlistManager.localPlaylists.isEmpty()) {
                        val list = withContext(DispatcherIO) {
                            loadLocalPlaylists(getMusicStoragePath())
                        }
                        if (list.isNotEmpty()) {
                            playlistManager.localPlaylists.clear()
                            playlistManager.localPlaylists.addAll(list)
                        }
                    }
                    val playlist = playlistManager.localPlaylists.firstOrNull {
                        it.id == session.id || it.title.equals(session.title, ignoreCase = true)
                    }
                    if (playlist != null) {
                        coordinator.openLocalPlaylist(playlist, restoreTrackId = session.lastTrackId)
                    } else {
                        coordinator.loadDownloadedTracksPlaylist(restoreTrackId = session.lastTrackId)
                    }
                    if (!wasTracksListVisible) onSetTracksListVisible(false)
                }
            }
            LastPlaybackType.CUSTOM_SOURCE -> {
                val path = session.path
                val source = localMediaManager.customSources.firstOrNull { it.id == session.sourceId || it.path == path }
                if (source != null) {
                    coordinator.openCustomSource(source, restoreTrackId = session.lastTrackId)
                } else if (!path.isNullOrBlank()) {
                    coordinator.openFolderPlaylist(
                        folderPath = path,
                        folderName = session.title ?: "Папка",
                        restoreTrackId = session.lastTrackId,
                        isRecursive = session.isRecursive,
                    )
                } else {
                    coordinator.loadDownloadedTracksPlaylist(restoreTrackId = session.lastTrackId)
                }
                if (!wasTracksListVisible) onSetTracksListVisible(false)
            }
            LastPlaybackType.CUSTOM_FOLDER -> {
                val path = session.path
                if (!path.isNullOrBlank()) {
                    val source = localMediaManager.customSources.firstOrNull { it.id == session.sourceId || it.path == path }
                    coordinator.openFolderPlaylist(
                        folderPath = path,
                        folderName = session.title ?: "Папка",
                        source = source,
                        restoreTrackId = session.lastTrackId,
                        isRecursive = session.isRecursive,
                    )
                } else {
                    coordinator.loadDownloadedTracksPlaylist(restoreTrackId = session.lastTrackId)
                }
                if (!wasTracksListVisible) onSetTracksListVisible(false)
            }
            LastPlaybackType.YANDEX_USER_PLAYLIST -> {
                val kind = session.kind
                val uid = session.uid
                val uuid = session.uuid
                val title = session.title ?: "Плейлист"
                if (kind != null && kind > 0L && uid != null && uid > 0L) {
                    coordinator.loadPlaylistTracks(uid, kind, title, restoreTrackId = session.lastTrackId)
                } else if (!uuid.isNullOrBlank()) {
                    coordinator.loadPlaylistByUuid(uuid, title, restoreTrackId = session.lastTrackId)
                } else {
                    coordinator.loadDownloadedTracksPlaylist(restoreTrackId = session.lastTrackId)
                }
                if (!wasTracksListVisible) onSetTracksListVisible(false)
            }
            LastPlaybackType.YANDEX_UUID -> {
                val uuid = session.uuid
                if (!uuid.isNullOrBlank()) {
                    coordinator.loadPlaylistByUuid(uuid, session.title, restoreTrackId = session.lastTrackId)
                } else {
                    coordinator.loadDownloadedTracksPlaylist(restoreTrackId = session.lastTrackId)
                }
                if (!wasTracksListVisible) onSetTracksListVisible(false)
            }
            LastPlaybackType.YANDEX_CHART -> {
                val chartId = session.chartId ?: "russia"
                coordinator.loadChart(chartId, chartTitle = session.title, restoreTrackId = session.lastTrackId)
                if (!wasTracksListVisible) onSetTracksListVisible(false)
            }
            LastPlaybackType.YANDEX_LIKES -> {
                coordinator.loadLikesPlaylist(restoreTrackId = session.lastTrackId)
                if (!wasTracksListVisible) onSetTracksListVisible(false)
            }
            LastPlaybackType.YANDEX_HISTORY -> {
                coordinator.loadHistory(restoreTrackId = session.lastTrackId)
                if (!wasTracksListVisible) onSetTracksListVisible(false)
            }
            LastPlaybackType.ARTIST -> {
                val artistId = session.artistId
                if (!artistId.isNullOrBlank()) {
                    coordinator.loadArtistTracks(artistId, session.artistName, restoreTrackId = session.lastTrackId)
                } else {
                    coordinator.loadDownloadedTracksPlaylist(restoreTrackId = session.lastTrackId)
                }
                if (!wasTracksListVisible) onSetTracksListVisible(false)
            }
            LastPlaybackType.ALBUM -> {
                session.albumId?.let { coordinator.loadAlbumTracks(it, session.title.orEmpty(), session.lastTrackId) }
                if (!wasTracksListVisible) onSetTracksListVisible(false)
            }
            LastPlaybackType.WAVE -> Unit
        }
    }
}
