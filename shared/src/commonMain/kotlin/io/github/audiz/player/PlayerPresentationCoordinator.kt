package io.github.audiz.player

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import io.github.audiz.DispatcherIO
import io.github.audiz.TrackPlaySource
import io.github.audiz.download.DownloadManager
import io.github.audiz.external.defaultYouTubeCoverUrl
import io.github.audiz.localFileExists
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.isLocal
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.playlist.PlaylistManager
import io.github.audiz.shareTrackFile
import io.github.audiz.wave.WaveDisplayInfo
import io.github.audiz.wave.WaveManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PlayerPresentationCoordinator(
    private val scope: CoroutineScope,
    private val launchSafe: (suspend CoroutineScope.() -> Unit) -> Job,
    private val playbackManager: PlaybackManager,
    private val playlistManager: PlaylistManager,
    private val downloadManager: DownloadManager,
    private val waveManager: WaveManager,
    private val trackPlayStatsStore: TrackPlayStatsStore,
    private val getLoadedTracks: () -> List<FullTrackInfo>,
    private val getTrackStatsVersion: () -> Int,
    private val getCurrentWaveDisplay: () -> WaveDisplayInfo?,
    private val isMobileUi: () -> Boolean,
    private val isSpectrumVisualizerEnabled: () -> Boolean,
    private val onPlayNextTrack: (TrackPlaySource) -> Unit,
    private val onShowMessage: (String) -> Unit,
    private val onError: (String?) -> Unit,
) {
    private data class PlayerLibraryState(
        val trackId: String? = null,
        val savedToDisk: Boolean = false,
        val playlistCount: Int = 0,
    )

    private var playerLibraryState by mutableStateOf(PlayerLibraryState())

    var isSharingTrack by mutableStateOf(false)
        private set

    val playerTrackArtists by derivedStateOf {
        val id = playbackManager.trackId
        if (id == null) {
            waveManager.currentWaveTrack?.artists.orEmpty()
        } else {
            val waveTrack = waveManager.currentWaveTrack
            if (waveTrack != null && PlaybackQueueManager.isSameTrack(waveTrack, id) && waveTrack.artists.isNotEmpty()) {
                waveTrack.artists
            } else {
                playbackManager.findTrackInfo(id)?.artists.orEmpty()
            }
        }
    }

    val playerCoverUri: String?
        get() {
            val id = playbackManager.trackId
            val isLocal = isLocalTrackId(id)
            if (isLocal) {
                return playbackManager.coverUri
                    ?: getLoadedTracks().firstOrNull { it.id == id }?.coverUri
                    ?: if (waveManager.isWaveMode) waveManager.currentWaveTrack?.takeIf { it.id == id }?.coverUri else null
            }
            return playbackManager.coverUri
                ?: getCurrentPlayingTrackInfo()?.coverUri
                ?: (if (waveManager.isWaveMode) waveManager.currentWaveTrack?.coverUri else null)
                ?: defaultYouTubeCoverUrl(id ?: if (waveManager.isWaveMode) waveManager.currentWaveTrack?.id else null)
        }

    val isCurrentTrackLocal: Boolean
        get() {
            val id = playbackManager.trackId ?: waveManager.currentWaveTrack?.id ?: return false
            return isLocalTrackId(id)
        }

    val isCurrentTrackLiked: Boolean
        get() {
            playlistManager.likesRevision
            val actionTrack = playerActionTrack()
            if (actionTrack != null && playlistManager.isTrackLiked(actionTrack)) return true
            val currentWave = waveManager.currentWaveTrack
            val id = playbackManager.trackId ?: currentWave?.id
            val title = playbackManager.trackTitle.ifBlank { currentWave?.title.orEmpty() }
            val artist = playbackManager.artistName.ifBlank { currentWave?.artists?.joinToString { it.name }.orEmpty() }
            val artistNames = playerTrackArtists.map { it.name }.ifEmpty { currentWave?.artists?.map { it.name }.orEmpty() }
            return playlistManager.isTrackLiked(
                trackId = id,
                title = title,
                artist = artist,
                artists = artistNames,
                version = actionTrack?.version ?: currentWave?.version,
            )
        }

    val isCurrentTrackDisliked: Boolean
        get() {
            val id = playbackManager.trackId ?: waveManager.currentWaveTrack?.id
            return playlistManager.isTrackDisliked(id)
        }

    fun startObservingLibraryState() {
        scope.launch {
            snapshotFlow { Triple(playerActionTrack(), playlistManager.playlistsVersion, downloadManager.downloadVersion) }
                .collectLatest { (track) ->
                    playerLibraryState = if (track == null) {
                        PlayerLibraryState()
                    } else {
                        withContext(DispatcherIO) {
                            PlayerLibraryState(
                                trackId = track.id,
                                savedToDisk = !track.isLocal && downloadManager.isTrackDownloaded(
                                    track.artists.joinToString { it.name },
                                    track.title,
                                ),
                                playlistCount = playlistManager.getTrackPlaylistsCount(track),
                            )
                        }
                    }
                }
        }
    }

    fun getCurrentPlayingTrackInfo(): FullTrackInfo? {
        val id = playbackManager.trackId
        if (id != null) {
            val loaded = playbackManager.findTrackInfo(id)
                ?: getLoadedTracks().firstOrNull { it.id == id || it.realId == id }
            if (loaded != null) return loaded
            if (waveManager.currentWaveTrack?.id == id) return waveManager.currentWaveTrack
            val cleanArtist = playbackManager.artistName.ifBlank { "Unknown Artist" }
            val cleanTitle = playbackManager.trackTitle.ifBlank { "Unknown Track" }
            val filePath = playbackManager.currentPlayingFilePath
            val isLocal = isLocalTrackId(id)
            return FullTrackInfo(
                id = id,
                realId = if (isLocal) (filePath ?: id.removePrefix("local:")) else null,
                title = cleanTitle,
                available = true,
                durationMs = playbackManager.durationMs,
                artists = listOf(FullArtistInfo(id = 0L, name = cleanArtist)),
                albums = listOf(FullAlbumInfo(id = playbackManager.albumId ?: 0L, title = "")),
            )
        }
        if (waveManager.isWaveMode) {
            return waveManager.currentWaveTrack ?: playbackManager.plannedNextTrack
        }
        return playbackManager.plannedNextTrack
    }

    fun playerActionTrack(): FullTrackInfo? = getCurrentPlayingTrackInfo() ?: waveManager.currentWaveTrack

    fun playerUiState(showWavePreview: Boolean): PlayerUiState {
        val currentWave = waveManager.currentWaveTrack
        val preview = currentWave.takeIf { showWavePreview }
        val trackId = playbackManager.trackId
        val isLocal = isLocalTrackId(trackId ?: currentWave?.id)
        val isWave = waveManager.isWaveMode || (trackId == null && preview != null)
        val wave = getCurrentWaveDisplay().takeIf { isWave }
        val target = playerActionTrack()
        val library = playerLibraryState.takeIf { it.trackId == target?.id }
        val likedNow = isCurrentTrackLiked
        return PlayerUiState(
            trackId = trackId ?: currentWave?.id,
            trackArtists = playerTrackArtists,
            trackTitle = playbackManager.trackTitle.ifEmpty { preview?.title ?: "Выберите трек" },
            artistName = playbackManager.artistName.ifEmpty { preview?.artists?.joinToString { it.name }.orEmpty() },
            coverUri = playerCoverUri ?: currentWave?.coverUri.takeIf { isWave },
            isPlaying = playbackManager.isPlaying,
            isPaused = playbackManager.isPaused,
            durationMs = playbackManager.durationMs,
            volume = playbackManager.volume,
            bitrate = playbackManager.bitrate,
            isShuffle = playbackManager.isShuffleEnabled,
            repeatMode = playbackManager.repeatMode,
            isNextLoading = playbackManager.isNextLoading,
            isPrevLoading = playbackManager.isPrevLoading,
            isPlayLoading = playbackManager.isPlayLoading,
            isFavorite = likedNow,
            softFavoriteLevel = if (likedNow) 0f else currentTrackSoftLikeLevel(target),
            isDisliked = !isLocal && isCurrentTrackDisliked,
            isLocalTrack = isLocal,
            isOverriddenStream = !isLocal && playbackManager.isCurrentStreamOverridden,
            canSaveTrack = trackId != null && !isLocal,
            isSavedToDisk = !isLocal && library?.savedToDisk == true,
            isSavingToDisk = !isLocal && downloadManager.isCurrentTrackSavingToDisk,
            isSharing = isSharingTrack,
            hasTrackCandidate = target != null,
            playlistCount = library?.playlistCount ?: 0,
            isWave = isWave,
            waveSource = waveManager.activeWaveSource,
            waveTitle = wave?.fullTitle,
            waveCompactTitle = wave?.compactTitle,
            waveTags = wave?.tags.orEmpty(),
            isMobile = isMobileUi(),
            upNextCount = playbackManager.upNextQueue.state.pending.size,
            isSpectrumVisualizerEnabled = isSpectrumVisualizerEnabled(),
        )
    }

    fun saveOrManagePlayerTrack(onManage: (FullTrackInfo) -> Unit) {
        val id = playbackManager.trackId ?: return
        if (isLocalTrackId(id) || downloadManager.isCurrentTrackSavingToDisk) return
        val track = playerActionTrack() ?: return
        val title = playbackManager.trackTitle
        val artist = playbackManager.artistName
        launchSafe {
            val saved = withContext(DispatcherIO) {
                downloadManager.isTrackDownloaded(artist, title)
            }
            if (playbackManager.trackId != id || downloadManager.isCurrentTrackSavingToDisk) return@launchSafe
            if (saved) onManage(track) else downloadManager.downloadTrack(id, title, artist)
        }
    }

    fun shareCurrentTrack() {
        val currentWave = waveManager.currentWaveTrack
        val trackId = playbackManager.trackId ?: currentWave?.id ?: return
        val title = playbackManager.trackTitle.ifBlank { currentWave?.title ?: "" }
        val artist = playbackManager.artistName.ifBlank { currentWave?.artists?.joinToString { it.name } ?: "" }
        val albumId = playbackManager.albumId ?: currentWave?.albums?.firstOrNull()?.id

        // Если файл уже есть на диске — передаём его путь; иначе отправляем ссылку без скачивания.
        val existingFilePath = playbackManager.currentPlayingFilePath?.takeIf { localFileExists(it) }
            ?: downloadManager.getDownloadedTrackPath(artist, title)

        try {
            shareTrackFile(
                filePath = existingFilePath ?: "",
                title = title,
                artist = artist,
                trackId = trackId,
                albumId = albumId,
            )
            onShowMessage("📋 Ссылка на трек скопирована в буфер обмена")
        } catch (e: Exception) {
            onError("Ошибка при отправке трека: ${e.message}")
        }
    }

    fun toggleLikeCurrentTrack() {
        val currentWave = waveManager.currentWaveTrack
        val trackId = playbackManager.trackId ?: currentWave?.id ?: return
        val actionTrack = playerActionTrack()
        if (actionTrack != null) {
            playlistManager.toggleLikeTrack(actionTrack)
        } else {
            val title = playbackManager.trackTitle.ifBlank { currentWave?.title.orEmpty() }
            val artist = playbackManager.artistName.ifBlank { currentWave?.artists?.joinToString { it.name }.orEmpty() }
            val artists = playerTrackArtists.map { it.name }.ifEmpty { currentWave?.artists?.map { it.name }.orEmpty() }
            val albumId = playbackManager.albumId ?: currentWave?.albums?.firstOrNull()?.id
            playlistManager.toggleLike(
                trackId = trackId,
                albumId = albumId,
                title = title,
                artist = artist,
                artists = artists,
                coverUri = playerCoverUri ?: currentWave?.coverUri,
                durationMs = playbackManager.durationMs,
                version = currentWave?.version,
            )
        }
        val likedNow = isCurrentTrackLiked
        playbackManager.systemMediaControls.updateLikedState(likedNow)
        if (actionTrack != null) {
            waveManager.onOurWaveTrackLikeChanged(actionTrack, liked = likedNow)
        }
    }

    fun toggleLikeTrack(track: FullTrackInfo) {
        playlistManager.toggleLikeTrack(track)
        val likedNow = playlistManager.isTrackLiked(track)
        waveManager.onOurWaveTrackLikeChanged(track, liked = likedNow)
        val currentId = playbackManager.trackId ?: waveManager.currentWaveTrack?.id
        if (currentId != null && PlaybackQueueManager.isSameTrack(track, currentId)) {
            playbackManager.systemMediaControls.updateLikedState(likedNow)
        }
    }

    fun dislikeCurrentTrackAndSkip() {
        if (isCurrentTrackLocal) {
            onPlayNextTrack(TrackPlaySource.PLAY)
            return
        }
        val currentWave = waveManager.currentWaveTrack
        val trackId = playbackManager.trackId ?: currentWave?.id ?: run {
            onPlayNextTrack(TrackPlaySource.PLAY)
            return
        }
        val albumId = playbackManager.albumId ?: currentWave?.albums?.firstOrNull()?.id
        playlistManager.dislikeTrack(trackId, albumId) {
            waveManager.markActiveTrackDisliked(trackId)
            onPlayNextTrack(TrackPlaySource.PLAY)
        }
        playbackManager.systemMediaControls.updateLikedState(false)
    }

    fun toggleDislikeCurrentTrack() {
        if (isCurrentTrackLocal) return
        val currentWave = waveManager.currentWaveTrack
        val trackId = playbackManager.trackId ?: currentWave?.id ?: return
        val albumId = playbackManager.albumId ?: currentWave?.albums?.firstOrNull()?.id
        playlistManager.toggleDislike(trackId, albumId) {
            waveManager.markActiveTrackDisliked(trackId)
            onPlayNextTrack(TrackPlaySource.PLAY)
        }
        val isLikedNow = playlistManager.isTrackLiked(trackId)
        playbackManager.systemMediaControls.updateLikedState(isLikedNow)
    }

    private fun currentTrackSoftLikeLevel(track: FullTrackInfo?): Float {
        getTrackStatsVersion() // Подписка Compose на обновления статистики прослушиваний.
        val target = track ?: return 0f
        return trackPlayStatsStore.trackSoftLikeLevel(target)
    }
}
