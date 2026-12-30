package io.github.audiz.tracklist

import io.github.audiz.DispatcherIO
import io.github.audiz.TrackPlaySource
import io.github.audiz.TracksListOrigin
import io.github.audiz.api.MusicRepository
import io.github.audiz.download.DownloadManager
import io.github.audiz.external.isSoundCloudTrackId
import io.github.audiz.external.isYouTubeTrackId
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.local.LocalMediaManager
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.LocalSourceType
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.SearchResults
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.player.PlaybackManager
import io.github.audiz.player.PlaybackSessionManager
import io.github.audiz.player.resolvePlayerArtist
import io.github.audiz.playlist.PlaylistManager
import io.github.audiz.search.SearchCoordinator
import io.github.audiz.search.SearchSuggestion
import io.github.audiz.search.SearchSuggestionType
import io.github.audiz.search.SuggestionPlaylistRef
import io.github.audiz.wave.WaveManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext

internal class TrackListActionsCoordinator(
    private val launchSafe: (suspend CoroutineScope.() -> Unit) -> Job,
    private val repository: MusicRepository,
    private val searchCoordinator: () -> SearchCoordinator,
    private val playlistManager: PlaylistManager,
    private val downloadManager: DownloadManager,
    private val localMediaManager: LocalMediaManager,
    private val playbackManager: PlaybackManager,
    private val playbackSessionManager: PlaybackSessionManager,
    private val waveManager: WaveManager,
    private val trackListNavigation: TrackListNavigation<TrackListCoordinator>,
    private val getMusicStoragePath: () -> String,
    private val isYouTubeEnabled: () -> Boolean,
    private val isSoundCloudEnabled: () -> Boolean,
    private val getSearchResult: () -> SearchResults?,
    private val getCurrentPlayingTrackInfo: () -> FullTrackInfo?,
    private val getHomeFreshTracks: () -> List<FullTrackInfo>,
    private val onCloseTrackListPreview: () -> Unit,
    private val onCloseArtistTracks: () -> Unit,
    private val onLoadArtistTracks: (artistId: String, artistName: String?) -> Unit,
    private val onOpenLocalPlaylist: (LocalPlaylist) -> Unit,
    private val onLoadPlaylist: (PlaylistInfo) -> Unit,
    private val onOpenFolderPlaylist: (folderPath: String, folderName: String, source: CustomMediaSource?, origin: TracksListOrigin) -> Unit,
    private val onOpenCustomSource: (CustomMediaSource) -> Unit,
    private val onLoadDownloadedTracksPlaylist: () -> Unit,
    private val onRequestScrollToTrack: (String) -> Unit,
    private val onHighlightTrack: (String) -> Unit,
    private val onPlayNextTrack: (TrackPlaySource) -> Unit,
    private val onShowMessage: (String) -> Unit,
    private val onError: (String?) -> Unit,
) {
    private var artistLookupJob: Job? = null

    private val displayed: TrackListCoordinator
        get() = trackListNavigation.displayed

    fun selectSearchSuggestion(suggestion: SearchSuggestion) {
        val search = searchCoordinator()
        search.cancelSearch()
        search.searchQuery = suggestion.title
        val playlistRef = suggestion.playlist
        when {
            playlistRef != null -> {
                val targetTrackId = suggestion.localTrack?.id ?: suggestion.track?.id
                openTrackInPlaylist(playlistRef, targetTrackId, suggestion.title)
            }
            suggestion.type == SearchSuggestionType.LOCAL_TRACK -> suggestion.localTrack?.let {
                openLocalTrackInDownloadedList(it)
            } ?: search.performSearch()
            suggestion.type == SearchSuggestionType.ARTIST -> suggestion.artist?.let {
                onLoadArtistTracks(it.id, it.name)
            } ?: search.performSearch()
            else -> search.performSearch()
        }
    }

    private fun openTrackInPlaylist(
        playlistRef: SuggestionPlaylistRef,
        trackId: String?,
        trackTitle: String,
    ) {
        val search = searchCoordinator()
        search.searchQuery = trackTitle
        search.clearSearch()
        onCloseArtistTracks()

        when (playlistRef) {
            is SuggestionPlaylistRef.Local -> onOpenLocalPlaylist(playlistRef.playlist)
            is SuggestionPlaylistRef.Yandex -> onLoadPlaylist(playlistRef.playlist)
        }

        if (!trackId.isNullOrBlank()) {
            onRequestScrollToTrack(trackId)
            onHighlightTrack(trackId)
        }
    }

    fun openLocalTrackInDownloadedList(track: FullTrackInfo) {
        val search = searchCoordinator()
        search.searchQuery = track.title
        search.clearSearch()
        onCloseArtistTracks()

        val filePath = (track.realId ?: track.id.removePrefix("local:")).replace('\\', '/')
        val storagePath = getMusicStoragePath().trim().replace('\\', '/')

        val matchingCustomSource = localMediaManager.customSources.firstOrNull { src ->
            val srcPath = src.path.trim().replace('\\', '/')
            when (src.type) {
                LocalSourceType.FOLDER -> filePath == srcPath || filePath.startsWith(srcPath.trimEnd('/') + "/")
                LocalSourceType.SINGLE_FILE -> filePath.equals(srcPath, ignoreCase = true)
                LocalSourceType.PLAYLIST_FILE -> {
                    localMediaManager.parseM3uFile(src.path).any { it.replace('\\', '/').equals(filePath, ignoreCase = true) }
                }
            }
        }

        val inStoragePath = storagePath.isNotBlank() && (
            filePath == storagePath || filePath.startsWith(storagePath.trimEnd('/') + "/")
        )

        if (matchingCustomSource != null && (!inStoragePath || matchingCustomSource.path.length >= storagePath.length)) {
            when (matchingCustomSource.type) {
                LocalSourceType.FOLDER -> onOpenFolderPlaylist(
                    matchingCustomSource.path,
                    matchingCustomSource.name,
                    matchingCustomSource,
                    TracksListOrigin.HOME,
                )
                else -> onOpenCustomSource(matchingCustomSource)
            }
        } else {
            onLoadDownloadedTracksPlaylist()
        }

        onRequestScrollToTrack(track.id)
        onHighlightTrack(track.id)
    }

    fun openCurrentTrackArtist(
        artist: FullArtistInfo? = null,
        onOpened: () -> Unit = {},
    ) {
        val track = getCurrentPlayingTrackInfo() ?: return
        val artistName = artist?.name?.takeIf { it.isNotBlank() } ?: playbackManager.artistName
        artistLookupJob?.cancel()
        artistLookupJob = launchSafe {
            try {
                val resolved = withContext(DispatcherIO) {
                    resolvePlayerArtist(
                        track = track,
                        fallbackName = artistName,
                        getTrackDetails = { repository.getTracksDetails(listOf(it)).result.firstOrNull() },
                        searchArtists = { name ->
                            repository.searchInstant(name).items.mapNotNull { it.artist }
                        },
                        preferredArtist = artist,
                    )
                }
                if (resolved == null) {
                    onError("Не удалось найти исполнителя «$artistName» в каталоге Яндекс Музыки.")
                    return@launchSafe
                }
                onLoadArtistTracks(resolved.id.toString(), resolved.name)
                displayed.tracksListOrigin = TracksListOrigin.MOBILE_PLAYER
                onOpened()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError("Не удалось открыть треки исполнителя: ${e.message}")
            }
        }
    }

    fun downloadCurrentTrackListToLocal() {
        val active = displayed
        if (active.isDownloadedTracksScreen) return
        val cleanTitle = active.currentScreenTitle.removeSuffix(" [Офлайн-кеш]").trim().ifBlank { "Мой плейлист" }
        val sourceKey = active.currentCacheKey ?: cleanTitle
        val orderedTrackIds = if (!active.sortOrder.isDefault && active.loadedTracks.isNotEmpty()) {
            val loadedIds = active.loadedTracks.map { it.id }
            val loadedIdSet = loadedIds.mapTo(HashSet(loadedIds.size * 2)) { normalizeCanonicalTrackId(it) }
            val unloadedTail = active.allTrackIds.filter { normalizeCanonicalTrackId(it) !in loadedIdSet }
            loadedIds + unloadedTail
        } else {
            active.allTrackIds.toList()
        }
        playlistManager.downloadTrackListToLocal(
            title = cleanTitle,
            trackIds = orderedTrackIds,
            knownTracks = active.loadedTracks.toList(),
            description = active.viewedUserPlaylist?.description ?: "",
            sourceKey = sourceKey,
        )
    }

    fun downloadSelectedTracksToLocal(selectedTracks: List<FullTrackInfo>) {
        val active = displayed
        if (active.isDownloadedTracksScreen || selectedTracks.isEmpty()) return
        val cleanTitle = active.currentScreenTitle.removeSuffix(" [Офлайн-кеш]").trim().ifBlank { "Мой плейлист" }
        val sourceKey = active.currentCacheKey ?: cleanTitle
        playlistManager.downloadTrackListToLocal(
            title = cleanTitle,
            trackIds = selectedTracks.map { it.id },
            knownTracks = selectedTracks,
            description = active.viewedUserPlaylist?.description ?: "",
            sourceKey = sourceKey,
        )
    }

    fun getUndownloadedExternalTracksInCurrentList(): List<FullTrackInfo> {
        @Suppress("UNUSED_VARIABLE")
        val version = downloadManager.downloadVersion
        val active = displayed
        if (active.isDownloadedTracksScreen || active.currentCacheKey != "likes") return emptyList()
        val ytEnabled = isYouTubeEnabled()
        val scEnabled = isSoundCloudEnabled()
        return active.loadedTracks.filter { track ->
            val enabledExternal = (isYouTubeTrackId(track.id) && ytEnabled) ||
                (isSoundCloudTrackId(track.id) && scEnabled)
            if (!enabledExternal || isLocalTrackId(track.realId)) return@filter false
            val artist = track.artists.firstOrNull()?.name?.trim().orEmpty()
            val formattedTitle = LocalTrackResolver.formatTrackTitle(track.title, track.version)
            downloadManager.getDownloadedTrackPath(artist, formattedTitle) == null &&
                downloadManager.getDownloadedTrackPath(track.artists.joinToString(", ") { it.name }, formattedTitle) == null
        }
    }

    fun downloadExternalTracksInCurrentListToLocal() {
        val externalTracks = getUndownloadedExternalTracksInCurrentList()
        if (externalTracks.isEmpty()) {
            onShowMessage("✅ Все внешние любимые треки уже сохранены на диск")
            return
        }
        val onlyYouTube = externalTracks.all { isYouTubeTrackId(it.id) }
        val title = if (onlyYouTube) "Любимые из YouTube" else "Любимые внешние треки"
        playlistManager.downloadTrackListToLocal(
            title = title,
            trackIds = externalTracks.map { it.id },
            knownTracks = externalTracks,
            sourceKey = "likes_external",
            createLocalPlaylist = false,
        )
    }

    fun deleteTrack(trackId: String, trackTitle: String, artistName: String) {
        val cleanId = trackId.removePrefix("local:")
        val foundTrack = displayed.loadedTracks.firstOrNull {
            it.id == trackId || it.realId == trackId ||
                it.id.removePrefix("local:") == cleanId ||
                it.realId?.removePrefix("local:") == cleanId
        }
        val effectiveTrackId: String = when {
            isLocalTrackId(trackId) -> trackId
            !foundTrack?.realId.isNullOrBlank() -> foundTrack!!.realId!!
            foundTrack != null && isLocalTrackId(foundTrack.id) -> foundTrack.id
            else -> trackId
        }
        val playingPath = playbackManager.currentPlayingFilePath?.removePrefix("local:")
        val isCurrentlyPlayingThis = playbackManager.trackId == trackId ||
            playbackManager.trackId?.removePrefix("local:") == cleanId ||
            playingPath == cleanId
        val finalTrackId = if (isCurrentlyPlayingThis && playingPath != null && !isLocalTrackId(effectiveTrackId)) {
            playingPath
        } else {
            effectiveTrackId
        }
        val effectiveTitle = trackTitle.ifBlank { foundTrack?.title ?: "" }
        val effectiveArtist = artistName.ifBlank { foundTrack?.artists?.joinToString { it.name } ?: "" }
        downloadManager.deleteTrack(finalTrackId, effectiveTitle, effectiveArtist)
    }

    fun handleTrackDeleted(trackId: String, wasPlaying: Boolean, removePlaylistEntries: Boolean) {
        val cleanId = trackId.removePrefix("local:")
        val queueTracks = trackListNavigation.active.loadedTracks
        val removedIndex = queueTracks.indexOfFirst {
            it.id == trackId || it.realId == trackId ||
                it.id.removePrefix("local:") == cleanId ||
                it.realId?.removePrefix("local:") == cleanId
        }

        trackListNavigation.active.removeTrack(trackId)
        if (trackListNavigation.isPreview) displayed.removeTrack(trackId)

        if (removePlaylistEntries) playlistManager.removeTrackFileFromAllPlaylists(cleanId)

        if (waveManager.isWaveMode) {
            if (wasPlaying && playbackManager.isPlayingUpNextTrack) {
                waveManager.removeTrackFromQueue(trackId, playNextIfCurrent = false)
                onPlayNextTrack(TrackPlaySource.PLAY)
            } else {
                waveManager.removeTrackFromQueue(trackId, playNextIfCurrent = wasPlaying)
            }
        } else if (wasPlaying) {
            if (queueTracks.isNotEmpty()) {
                val nextIndex = if (removedIndex != -1) removedIndex.coerceIn(0, queueTracks.size - 1) else 0
                val nextTrack = queueTracks[nextIndex]
                playTrack(
                    trackId = nextTrack.id,
                    trackTitle = nextTrack.title,
                    artistName = nextTrack.artists.joinToString { it.name },
                    albumId = nextTrack.albums.firstOrNull()?.id,
                    isManualSelection = false,
                )
            } else {
                playbackManager.stopPlayback()
            }
        }
    }

    fun playTrack(
        trackId: String,
        trackTitle: String,
        artistName: String,
        albumId: Long? = null,
        isManualSelection: Boolean = true,
        isWave: Boolean = false,
        source: TrackPlaySource = TrackPlaySource.PLAY,
        coverUriOverride: String? = null,
    ) {
        val cleanId = trackId.removePrefix("local:")
        val targetCoverUri = coverUriOverride ?: displayed.loadedTracks.firstOrNull {
            it.id == trackId || it.realId == trackId ||
                it.id.removePrefix("local:") == cleanId ||
                it.realId?.removePrefix("local:") == cleanId
        }?.coverUri
            ?: getSearchResult()?.items?.firstOrNull {
                it.track?.id == trackId || it.track?.id?.removePrefix("local:") == cleanId
            }?.track?.coverUri
            ?: waveManager.currentWaveTrack?.takeIf {
                it.id == trackId || it.id.removePrefix("local:") == cleanId
            }?.coverUri

        if (!isWave) {
            waveManager.resetWaveMode()
            playbackSessionManager.updateLastTrack(
                trackId = trackId,
                trackTitle = trackTitle,
                artistName = artistName,
                coverUri = targetCoverUri,
            )
        }

        playbackManager.playTrack(
            targetTrackId = trackId,
            targetTrackTitle = trackTitle,
            targetArtistName = artistName,
            targetAlbumId = albumId,
            targetCoverUri = targetCoverUri,
            isManualSelection = isManualSelection,
            isWave = isWave,
            source = source,
        )
    }

    fun playStandaloneTrack(track: FullTrackInfo) {
        playbackManager.standaloneTrack = track
        playTrack(
            trackId = track.id,
            trackTitle = track.title,
            artistName = track.artists.joinToString(", ") { it.name },
            albumId = track.albums.firstOrNull()?.id,
            coverUriOverride = track.coverUri,
        )
    }

    fun playHomeFreshTrack(track: FullTrackInfo) {
        onCloseTrackListPreview()
        val active = trackListNavigation.active
        val trio = getHomeFreshTracks()
        if (trio.isNotEmpty()) {
            active.loadedTracks.clear()
            active.loadedTracks.addAll(trio)
            playbackManager.refreshUpNextPreload()
        }
        playStandaloneTrack(track)
    }

    fun playStatisticsTrackList(tracks: List<FullTrackInfo>, startTrack: FullTrackInfo? = null) {
        val first = startTrack ?: tracks.firstOrNull() ?: return
        onCloseTrackListPreview()
        val active = trackListNavigation.active
        if (tracks.isNotEmpty()) {
            active.loadedTracks.clear()
            active.loadedTracks.addAll(tracks)
            playbackManager.refreshUpNextPreload()
        }
        playStandaloneTrack(first)
    }
}
