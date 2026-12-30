package io.github.audiz.playlist

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.snapshots.SnapshotStateSet
import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.api.generatePlayUuid
import io.github.audiz.currentTimeMillis
import io.github.audiz.deleteTrackFile
import io.github.audiz.download.DownloadManager
import io.github.audiz.exportPlaylistToM3u8
import io.github.audiz.external.isExternalTrackId
import io.github.audiz.getTracksFromLocalPaths
import io.github.audiz.likes.HiddenRecommendationsStore
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.TrackFeedbackCoordinator
import io.github.audiz.loadLocalPlaylists
import io.github.audiz.localFileExists
import io.github.audiz.models.ChartCollection
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.NewReleaseAlbum
import io.github.audiz.models.PersonalPlaylistItemData
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.YandexPlaylistDetails
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.resolveLocalPath
import io.github.audiz.saveLocalPlaylists
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PlaylistManager(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    private val getMusicStoragePath: () -> String,
    private val getAccessToken: () -> String,
    private val downloadManager: DownloadManager,
    private val onStatusMessage: (String) -> Unit = {},
    private val onError: (String) -> Unit = {},
    private val isYouTubeEnabled: () -> Boolean = { true },
    private val isSoundCloudEnabled: () -> Boolean = { true },
) {
    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        AppLogger.e("PlaylistManager", "❌ Uncaught coroutine exception: ${throwable.message}")
    }

    private fun launchSafe(block: suspend CoroutineScope.() -> Unit): Job {
        return scope.launch(Dispatchers.Main + coroutineExceptionHandler) {
            try {
                block()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLogger.e("PlaylistManager", "❌ Error in safe coroutine: ${t.message}")
            }
        }
    }

    private val playlistDownloader: PlaylistDownloader by lazy {
        PlaylistDownloader(
            scope = scope,
            repository = repository,
            downloadManager = downloadManager,
            localPlaylists = localPlaylists,
            getMusicStoragePath = getMusicStoragePath,
            findOrCreateSyncedLocalPlaylist = ::findOrCreateSyncedLocalPlaylist,
            notifyLocalPlaylistsChanged = ::notifyLocalPlaylistsChanged,
            onStatusMessage = onStatusMessage,
        )
    }

    private val cloudPlaylists = CloudPlaylistController(
        scope = scope,
        repository = repository,
        getMusicStoragePath = getMusicStoragePath,
        getAccessToken = getAccessToken,
        launchSafe = ::launchSafe,
        notifyPlaylistsChanged = ::notifyPlaylistsChanged,
        onStatusMessage = onStatusMessage,
    )

    private val feedbackCoordinator = TrackFeedbackCoordinator(
        scope = scope,
        repository = repository,
        getMusicStoragePath = getMusicStoragePath,
        getAccessToken = getAccessToken,
        downloadManager = downloadManager,
        launchSafe = ::launchSafe,
        isYouTubeEnabled = isYouTubeEnabled,
        isSoundCloudEnabled = isSoundCloudEnabled,
    )

    internal var onExternalTrackLiked: ((FullTrackInfo) -> Unit)?
        get() = feedbackCoordinator.onExternalTrackLiked
        set(value) {
            feedbackCoordinator.onExternalTrackLiked = value
        }

    val activeDownloadProgress: PlaylistDownloadProgress?
        get() = playlistDownloader.activeDownloadProgress

    val lastDownloadReport: PlaylistDownloadReport?
        get() = playlistDownloader.lastDownloadReport

    fun dismissDownloadReport() = playlistDownloader.dismissDownloadReport()

    fun cancelPlaylistDownload() = playlistDownloader.cancelPlaylistDownload()

    val personalPlaylists: SnapshotStateList<PersonalPlaylistItemData>
        get() = cloudPlaylists.personalPlaylists
    val isPersonalPlaylistsLoading: Boolean
        get() = cloudPlaylists.isPersonalPlaylistsLoading

    val editorialCharts: SnapshotStateList<ChartCollection>
        get() = cloudPlaylists.editorialCharts
    val editorialPlaylists: SnapshotStateList<PlaylistInfo>
        get() = cloudPlaylists.editorialPlaylists
    val editorialNewReleases: SnapshotStateList<NewReleaseAlbum>
        get() = cloudPlaylists.editorialNewReleases
    val isEditorialShowcaseLoading: Boolean
        get() = cloudPlaylists.isEditorialShowcaseLoading

    val localPlaylists = mutableStateListOf<LocalPlaylist>()
    var isLocalPlaylistsLoading by mutableStateOf(false)
        private set
    var onLocalPlaylistsChanged: (() -> Unit)? = null

    var playlistsVersion by mutableStateOf(0L)
        private set

    fun notifyPlaylistsChanged() {
        playlistsVersion++
    }

    private fun notifyLocalPlaylistsChanged() {
        notifyPlaylistsChanged()
        onLocalPlaylistsChanged?.invoke()
    }

    val userPlaylists: SnapshotStateList<PlaylistInfo>
        get() = cloudPlaylists.userPlaylists
    val isUserPlaylistsLoading: Boolean
        get() = cloudPlaylists.isUserPlaylistsLoading
    var currentOpenUserPlaylist: PlaylistInfo?
        get() = cloudPlaylists.currentOpenUserPlaylist
        set(value) {
            cloudPlaylists.currentOpenUserPlaylist = value
        }

    val userPlaylistsTrackIds: SnapshotStateMap<Long, Set<String>>
        get() = cloudPlaylists.userPlaylistsTrackIds

    val likedTrackIds: SnapshotStateSet<String>
        get() = feedbackCoordinator.likedTrackIds

    val dislikedTrackIds: SnapshotStateSet<String>
        get() = feedbackCoordinator.dislikedTrackIds

    internal val likedTracksStore: LikedTracksStore
        get() = feedbackCoordinator.likedTracksStore

    internal val hiddenRecommendationsStore: HiddenRecommendationsStore
        get() = feedbackCoordinator.hiddenRecommendationsStore

    val likesRevision: Long
        get() = feedbackCoordinator.likesRevision

    val totalLikedCount: Int
        get() = feedbackCoordinator.totalLikedCount

    suspend fun awaitLikedStoreLoaded() = feedbackCoordinator.awaitLikedStoreLoaded()

    suspend fun awaitHiddenStoreLoaded() = feedbackCoordinator.awaitHiddenStoreLoaded()

    fun isTrackHiddenLocally(track: FullTrackInfo): Boolean = feedbackCoordinator.isTrackHiddenLocally(track)

    fun isArtistHiddenFromRecommendations(artistName: String?): Boolean =
        feedbackCoordinator.isArtistHiddenFromRecommendations(artistName)

    fun isTrackOrArtistHidden(track: FullTrackInfo): Boolean = feedbackCoordinator.isTrackOrArtistHidden(track)

    fun toggleHiddenTrack(track: FullTrackInfo, yandexTrackId: String? = null): Boolean =
        feedbackCoordinator.toggleHiddenTrack(track, yandexTrackId)

    fun toggleHiddenArtist(artistName: String): Boolean = feedbackCoordinator.toggleHiddenArtist(artistName)

    internal fun getLikedTracksForList(): List<FullTrackInfo> = feedbackCoordinator.getLikedTracksForList()

    fun loadPersonalPlaylists() = cloudPlaylists.loadPersonalPlaylists()

    fun loadEditorialShowcase(forceRefresh: Boolean = false) = cloudPlaylists.loadEditorialShowcase(forceRefresh)

    fun loadUserPlaylists() = cloudPlaylists.loadUserPlaylists()

    fun loadLocalPlaylistsFromDisk() {
        launchSafe {
            isLocalPlaylistsLoading = true
            val storagePath = getMusicStoragePath()
            try {
                val list = withContext(DispatcherIO) {
                    loadLocalPlaylists(storagePath)
                }
                localPlaylists.clear()
                localPlaylists.addAll(list)
                notifyPlaylistsChanged()
                AppLogger.d("PlaylistManager", "Загружено локальных плейлистов: ${list.size}")
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLogger.e("PlaylistManager", "Ошибка загрузки локальных плейлистов: ${e.message}", e)
            } finally {
                isLocalPlaylistsLoading = false
            }
        }
    }

    fun createLocalPlaylist(title: String, description: String = "", sourceKey: String? = null): LocalPlaylist {
        val cleanTitle = title.trim().ifBlank { "Мой плейлист" }
        val cleanSourceKey = sourceKey?.trim()?.takeIf { it.isNotBlank() }
        val now = currentTimeMillis()
        val newPlaylist = LocalPlaylist(
            id = generatePlayUuid(),
            title = cleanTitle,
            description = description.trim(),
            createdAt = now,
            updatedAt = now,
            trackPaths = emptyList(),
            sourceKey = cleanSourceKey,
        )
        localPlaylists.add(0, newPlaylist)
        val storagePath = getMusicStoragePath()
        scope.launch(DispatcherIO) {
            saveLocalPlaylists(storagePath, localPlaylists.toList())
            notifyLocalPlaylistsChanged()
        }
        onStatusMessage("✅ Создан плейлист '$cleanTitle'")
        return newPlaylist
    }

    internal fun findOrCreateSyncedLocalPlaylist(
        title: String,
        description: String = "",
        sourceKey: String? = null,
    ): LocalPlaylist {
        val cleanTitle = title.removeSuffix(" [Офлайн-кеш]").trim().ifBlank { "Мой плейлист" }
        val cleanKey = sourceKey?.trim()?.takeIf { it.isNotBlank() }

        val byKey = cleanKey?.let { key -> localPlaylists.firstOrNull { it.sourceKey == key } }
        if (byKey != null) return byKey

        val byTitleIdx = localPlaylists.indexOfFirst { it.title.equals(cleanTitle, ignoreCase = true) }
        if (byTitleIdx >= 0) {
            val existing = localPlaylists[byTitleIdx]
            if (cleanKey != null && existing.sourceKey == null) {
                val linked = existing.copy(sourceKey = cleanKey, updatedAt = currentTimeMillis())
                localPlaylists[byTitleIdx] = linked
                return linked
            }
            return existing
        }

        return createLocalPlaylist(cleanTitle, description, sourceKey = cleanKey)
    }

    fun renameLocalPlaylist(playlistId: String, newTitle: String) {
        val idx = localPlaylists.indexOfFirst { it.id == playlistId }
        if (idx < 0) return
        val current = localPlaylists[idx]
        val cleanTitle = newTitle.trim().ifBlank { current.title }
        val updated = current.copy(title = cleanTitle, updatedAt = currentTimeMillis())
        localPlaylists[idx] = updated
        val storagePath = getMusicStoragePath()
        scope.launch(DispatcherIO) {
            saveLocalPlaylists(storagePath, localPlaylists.toList())
            notifyLocalPlaylistsChanged()
        }
        onStatusMessage("✅ Плейлист переименован в '$cleanTitle'")
    }

    fun deleteLocalPlaylist(playlistId: String, deleteDownloadedTracks: Boolean = true) {
        applyLocalPlaylistRemoval(
            playlistId = playlistId,
            deletePlaylist = true,
            deleteDownloadedTracks = deleteDownloadedTracks,
        )
    }

    fun applyLocalPlaylistRemoval(
        playlistId: String,
        deletePlaylist: Boolean,
        deleteDownloadedTracks: Boolean,
    ) {
        if (!deletePlaylist && !deleteDownloadedTracks) return
        val targetIndex = localPlaylists.indexOfFirst { it.id == playlistId }
        if (targetIndex < 0) return
        val targetPlaylist = localPlaylists[targetIndex]

        if (deletePlaylist) {
            localPlaylists.removeAll { it.id == playlistId }
        } else {
            localPlaylists[targetIndex] = targetPlaylist.copy(
                trackPaths = emptyList(),
                updatedAt = currentTimeMillis(),
            )
        }
        val storagePath = getMusicStoragePath()
        scope.launch(DispatcherIO) {
            saveLocalPlaylists(storagePath, localPlaylists.toList())
            notifyLocalPlaylistsChanged()

            if (deleteDownloadedTracks && targetPlaylist.trackPaths.isNotEmpty()) {
                val rawStorage = storagePath.trim()
                if (rawStorage.isNotBlank()) {
                    val normalizedStorage = resolveLocalPath(rawStorage).replace('\\', '/').trimEnd('/')

                    // Исключаем файлы, используемые другими локальными плейлистами.
                    val otherPlaylistsTracks = localPlaylists
                        .filter { it.id != playlistId }
                        .flatMap { it.trackPaths }
                        .mapNotNull { path ->
                            val clean = stripLocalPathDecorations(path)
                            val res = resolveLocalPath(clean).replace('\\', '/')
                            if (res.isNotBlank()) res.lowercase() else null
                        }
                        .toSet()

                    var deletedFilesCount = 0

                    for (rawTrackPath in targetPlaylist.trackPaths.distinct()) {
                        try {
                            val cleanTrack = stripLocalPathDecorations(rawTrackPath)
                            val resolved = resolveLocalPath(cleanTrack).replace('\\', '/')

                            val candidatePath = when {
                                localFileExists(resolved) -> resolved
                                localFileExists("$normalizedStorage/$cleanTrack") -> "$normalizedStorage/$cleanTrack"
                                else -> null
                            }

                            if (candidatePath != null) {
                                val normCandidate = resolveLocalPath(candidatePath).replace('\\', '/')

                                // Удаляем строго файлы внутри папки закачек приложения, не затрагивая личную медиатеку пользователя.
                                val isInsideAppStorage = normCandidate.startsWith("$normalizedStorage/", ignoreCase = true) ||
                                    normCandidate.startsWith("$normalizedStorage\\", ignoreCase = true)
                                val isUsedInAnotherPlaylist = normCandidate.lowercase() in otherPlaylistsTracks

                                if (isInsideAppStorage && !isUsedInAnotherPlaylist) {
                                    val deleted = deleteTrackFile(
                                        basePath = normalizedStorage,
                                        artist = "",
                                        trackTitle = "",
                                        localFilePath = normCandidate,
                                    )
                                    if (deleted) {
                                        deletedFilesCount++
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            AppLogger.e("PlaylistManager", "Ошибка при удалении трека плейлиста: ${e.message}")
                        }
                    }

                    if (deletedFilesCount > 0) {
                        LocalTrackResolver.invalidateAllCaches()
                        downloadManager.incrementDownloadVersion()
                        withContext(Dispatchers.Main) {
                            onStatusMessage(
                                if (deletePlaylist) {
                                    "🗑️ Плейлист и $deletedFilesCount скачанных треков удалены"
                                } else {
                                    "🗑️ Удалено $deletedFilesCount скачанных треков плейлиста"
                                }
                            )
                        }
                        return@launch
                    }
                }
            }

            withContext(Dispatchers.Main) {
                onStatusMessage(
                    if (deletePlaylist) "🗑️ Плейлист удален" else "🗑️ Треки плейлиста очищены"
                )
            }
        }
    }

    fun addTrackToLocalPlaylist(playlistId: String, track: FullTrackInfo, onComplete: ((Boolean) -> Unit)? = null) {
        val idx = localPlaylists.indexOfFirst { it.id == playlistId }
        if (idx < 0) {
            onComplete?.invoke(false)
            return
        }
        val playlist = localPlaylists[idx]

        launchSafe {
            onStatusMessage("⏳ Добавление в '${playlist.title}': ${track.title}...")
            val artistNames = track.artists.map { it.name }
            val artist = artistNames.firstOrNull()?.takeIf { it.isNotBlank() } ?: "Unknown Artist"
            val path = downloadManager.ensureTrackFile(
                trackId = track.id,
                trackTitle = track.title,
                artistName = artist,
                albumTitle = track.albums.firstOrNull()?.title,
                year = track.albums.firstOrNull()?.year?.toString(),
                coverUri = track.coverUri,
                version = track.version,
                allArtistNames = artistNames,
            )
            if (path == null) {
                onStatusMessage("❌ Не удалось сохранить трек на диск")
                onComplete?.invoke(false)
                return@launchSafe
            }

            if (!playlist.trackPaths.contains(path)) {
                val updated = playlist.copy(
                    trackPaths = playlist.trackPaths + path,
                    updatedAt = currentTimeMillis(),
                )
                localPlaylists[idx] = updated
                val storagePath = getMusicStoragePath()
                withContext(DispatcherIO) {
                    saveLocalPlaylists(storagePath, localPlaylists.toList())
                    notifyLocalPlaylistsChanged()
                }
                onStatusMessage("✅ Добавлено в '${playlist.title}': ${track.title}")
                onComplete?.invoke(true)
            } else {
                onStatusMessage("ℹ️ Трек уже в плейлисте '${playlist.title}'")
                onComplete?.invoke(true)
            }
        }
    }

    fun removeTrackFromLocalPlaylist(
        playlistId: String,
        trackPathOrId: String,
        onTrackRemoved: ((String) -> Unit)? = null,
    ) {
        val idx = localPlaylists.indexOfFirst { it.id == playlistId }
        if (idx < 0) return
        val playlist = localPlaylists[idx]
        val cleanPath = trackPathOrId.removePrefix("local:")
        val updatedList = playlist.trackPaths.filterNot { it == cleanPath || it == trackPathOrId }
        val updated = playlist.copy(trackPaths = updatedList, updatedAt = currentTimeMillis())
        localPlaylists[idx] = updated
        val storagePath = getMusicStoragePath()
        scope.launch(DispatcherIO) {
            saveLocalPlaylists(storagePath, localPlaylists.toList())
            notifyLocalPlaylistsChanged()
        }
        onTrackRemoved?.invoke(cleanPath)
        onStatusMessage("Удалено из плейлиста")
    }

    fun removeTrackFromLocalPlaylist(
        playlistId: String,
        track: FullTrackInfo,
        onTrackRemoved: ((String) -> Unit)? = null,
    ) {
        val idx = localPlaylists.indexOfFirst { it.id == playlistId }
        if (idx < 0) return
        val playlist = localPlaylists[idx]
        val cleanPath = (track.realId ?: track.id).removePrefix("local:")
        val rawId = track.id.removePrefix("local:")
        val downloadedPath = resolveDownloadedPath(track)
        val updatedList = playlist.trackPaths.filterNot { path ->
            path == cleanPath ||
                path == rawId ||
                path == track.id ||
                (downloadedPath != null && path == downloadedPath) ||
                (cleanPath.isNotBlank() && path.endsWith(cleanPath))
        }
        val updated = playlist.copy(trackPaths = updatedList, updatedAt = currentTimeMillis())
        localPlaylists[idx] = updated
        val storagePath = getMusicStoragePath()
        scope.launch(DispatcherIO) {
            saveLocalPlaylists(storagePath, localPlaylists.toList())
            notifyLocalPlaylistsChanged()
        }
        onTrackRemoved?.invoke(cleanPath)
        onStatusMessage("Удалено из плейлиста")
    }

    fun removeTrackFileFromAllPlaylists(trackPathOrId: String) {
        removeTrackFromLocalPlaylists(setOf(trackPathOrId))
    }

    private fun stripLocalPathDecorations(path: String): String =
        path.trim()
            .removePrefix("local:")
            .removePrefix("file://")
            .removePrefix("file:")
            .removeSurrounding("\"")
            .removeSurrounding("'")

    private fun normalizePlaylistPath(path: String): String =
        path.removePrefix("local:").removePrefix("file://").replace('\\', '/')

    internal fun localPlaylistsContaining(trackPaths: Set<String>): Set<String> {
        val keys = trackPaths.mapTo(mutableSetOf(), ::normalizePlaylistPath)
        return localPlaylists.filter { playlist ->
            playlist.trackPaths.any { normalizePlaylistPath(it) in keys }
        }.mapTo(mutableSetOf()) { it.id }
    }

    internal fun removeTrackFromLocalPlaylists(trackPaths: Set<String>, playlistIds: Set<String>? = null) {
        val keys = trackPaths.mapTo(mutableSetOf(), ::normalizePlaylistPath)
        var anyModified = false
        for (i in localPlaylists.indices) {
            val playlist = localPlaylists[i]
            if (playlistIds != null && playlist.id !in playlistIds) continue
            val filtered = playlist.trackPaths.filterNot { normalizePlaylistPath(it) in keys }
            if (filtered.size != playlist.trackPaths.size) {
                localPlaylists[i] = playlist.copy(trackPaths = filtered, updatedAt = currentTimeMillis())
                anyModified = true
            }
        }
        if (anyModified) {
            val storagePath = getMusicStoragePath()
            val updatedPlaylists = localPlaylists.toList()
            launchSafe {
                withContext(DispatcherIO) { saveLocalPlaylists(storagePath, updatedPlaylists) }
                notifyLocalPlaylistsChanged()
            }
        }
    }

    internal fun yandexPlaylistsContaining(trackId: String): List<PlaylistInfo> =
        cloudPlaylists.yandexPlaylistsContaining(trackId)

    fun createYandexPlaylist(title: String, onComplete: ((PlaylistInfo?) -> Unit)? = null) =
        cloudPlaylists.createYandexPlaylist(title, onComplete)

    fun renameYandexPlaylist(playlist: PlaylistInfo, newTitle: String, onComplete: ((Boolean) -> Unit)? = null) =
        cloudPlaylists.renameYandexPlaylist(playlist, newTitle, onComplete)

    fun addTrackToYandexPlaylist(playlist: PlaylistInfo, track: FullTrackInfo, onComplete: ((Boolean) -> Unit)? = null) =
        cloudPlaylists.addTrackToYandexPlaylist(playlist, track, onComplete)

    fun removeTrackFromYandexPlaylist(
        playlist: PlaylistInfo,
        track: FullTrackInfo,
        onTrackRemoved: ((String) -> Unit)? = null,
        onComplete: ((Boolean) -> Unit)? = null,
    ): Job? = cloudPlaylists.removeTrackFromYandexPlaylist(playlist, track, onTrackRemoved, onComplete)

    suspend fun loadYandexPlaylistDetails(playlist: PlaylistInfo): YandexPlaylistDetails? =
        cloudPlaylists.loadYandexPlaylistDetails(playlist)

    fun isTrackInLocalPlaylist(playlist: LocalPlaylist, track: FullTrackInfo): Boolean {
        val cleanPath = (track.realId ?: track.id).removePrefix("local:")
        val rawId = track.id.removePrefix("local:")

        if (playlist.trackPaths.any { path ->
            path == cleanPath ||
                path == rawId ||
                path == track.id ||
                (cleanPath.isNotBlank() && path.endsWith(cleanPath))
        }) {
            return true
        }

        val downloadedPath = resolveDownloadedPath(track)
        return downloadedPath != null && playlist.trackPaths.contains(downloadedPath)
    }

    private fun resolveDownloadedPath(track: FullTrackInfo): String? {
        @Suppress("UNUSED_VARIABLE")
        val version = downloadManager.downloadVersion
        val artistNames = track.artists.map { it.name }
        val displayTitle = LocalTrackResolver.formatTrackTitle(track.title, track.version)
        return downloadManager.localTrackResolver.getDownloadedTrackPathById(track.id)
            ?: downloadManager.localTrackResolver.getDownloadedTrackPathForArtists(artistNames, displayTitle)
            ?: if (!displayTitle.equals(track.title.trim(), ignoreCase = true)) {
                downloadManager.localTrackResolver.getDownloadedTrackPathForArtists(artistNames, track.title)
            } else {
                null
            }
    }

    fun isTrackInAnyPlaylist(track: FullTrackInfo): Boolean {
        if (!isExternalTrackId(track.id)) {
            val cleanTrackId = (track.realId?.ifBlank { null } ?: track.id).removePrefix("local:").substringBefore(":")
            val rawTrackId = track.id.removePrefix("local:").substringBefore(":")

            if (userPlaylistsTrackIds.values.any { ids ->
                ids.contains(cleanTrackId) || ids.contains(rawTrackId) || ids.contains(track.id)
            }) {
                return true
            }
        }

        return localPlaylists.any { isTrackInLocalPlaylist(it, track) }
    }

    fun getTrackPlaylistsCount(track: FullTrackInfo): Int {
        val cleanPath = (track.realId ?: track.id).removePrefix("local:")
        val rawId = track.id.removePrefix("local:")
        val downloadedPath = resolveDownloadedPath(track)

        var count = 0
        for (playlist in localPlaylists) {
            val matched = playlist.trackPaths.any { path ->
                path == cleanPath ||
                    path == rawId ||
                    path == track.id ||
                    (downloadedPath != null && path == downloadedPath) ||
                    (cleanPath.isNotBlank() && path.endsWith(cleanPath))
            }
            if (matched) {
                count++
            }
        }

        val cleanTrackId = (track.realId?.ifBlank { null } ?: track.id).removePrefix("local:").substringBefore(":")
        val rawTrackId = track.id.removePrefix("local:").substringBefore(":")

        for (ids in userPlaylistsTrackIds.values) {
            if (ids.contains(cleanTrackId) || ids.contains(rawTrackId) || ids.contains(track.id)) {
                count++
            }
        }
        return count
    }

    fun downloadYandexPlaylistToLocal(playlist: PlaylistInfo) =
        playlistDownloader.downloadYandexPlaylistToLocal(playlist)

    fun downloadTrackListToLocal(
        title: String,
        trackIds: List<String>,
        knownTracks: List<FullTrackInfo> = emptyList(),
        description: String = "",
        sourceKey: String? = null,
        fetchTrackIds: (suspend () -> List<String>)? = null,
        createLocalPlaylist: Boolean = true,
    ) = playlistDownloader.downloadTrackListToLocal(
        title = title,
        trackIds = trackIds,
        knownTracks = knownTracks,
        description = description,
        sourceKey = sourceKey,
        fetchTrackIds = fetchTrackIds,
        createLocalPlaylist = createLocalPlaylist,
    )

    fun exportLocalPlaylist(playlistId: String): String {
        val playlist = localPlaylists.firstOrNull { it.id == playlistId } ?: return ""
        val tracks = getTracksFromLocalPaths(playlist.trackPaths)
        val storagePath = getMusicStoragePath()
        val path = exportPlaylistToM3u8(storagePath, playlist, tracks)
        if (path.isNotEmpty()) {
            onStatusMessage("✅ Экспортирован в M3U8: ${playlist.title}")
        }
        return path
    }

    fun isTrackLiked(track: FullTrackInfo): Boolean = feedbackCoordinator.isTrackLiked(track)

    fun isTrackLiked(
        trackId: String?,
        title: String? = null,
        artist: String? = null,
        artists: List<String> = emptyList(),
        version: String? = null,
    ): Boolean = feedbackCoordinator.isTrackLiked(trackId, title, artist, artists, version)

    fun isTrackDisliked(trackId: String?): Boolean = feedbackCoordinator.isTrackDisliked(trackId)

    fun syncLikedTrackIds() = feedbackCoordinator.syncLikedTrackIds()

    fun toggleLikeTrack(track: FullTrackInfo) = feedbackCoordinator.toggleLikeTrack(track)

    fun toggleLike(
        trackId: String,
        albumId: Long? = null,
        title: String? = null,
        artist: String? = null,
        artists: List<String> = emptyList(),
        coverUri: String? = null,
        durationMs: Long = 0L,
        version: String? = null,
    ) = feedbackCoordinator.toggleLike(trackId, albumId, title, artist, artists, coverUri, durationMs, version)

    fun toggleDislike(trackId: String, albumId: Long? = null, onDisliked: (() -> Unit)? = null) =
        feedbackCoordinator.toggleDislike(trackId, albumId, onDisliked)

    fun dislikeTrack(trackId: String, albumId: Long? = null, onDisliked: (() -> Unit)? = null) =
        feedbackCoordinator.dislikeTrack(trackId, albumId, onDisliked)
}
