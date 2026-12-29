package io.github.audiz.playlist

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.api.generatePlayUuid
import io.github.audiz.currentTimeMillis
import io.github.audiz.download.DownloadManager
import io.github.audiz.download.TrackDownloadOutcome
import io.github.audiz.exportPlaylistToM3u8
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.getTracksFromLocalPaths
import io.github.audiz.likes.HiddenRecommendationsStore
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.PROVIDER_YANDEX
import io.github.audiz.likes.parseProviderTrackRef
import io.github.audiz.likes.toLikedTrackEntry
import io.github.audiz.likes.toPlaybackTrackInfo
import io.github.audiz.loadEditorialShowcaseCache
import io.github.audiz.loadLocalPlaylists
import io.github.audiz.loadPersonalPlaylistsCache
import io.github.audiz.loadUserPlaylistsCache
import io.github.audiz.models.ChartCollection
import io.github.audiz.models.EditorialShowcaseData
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.NewReleaseAlbum
import io.github.audiz.models.PersonalPlaylistItemData
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.util.AppLogger
import io.github.audiz.models.YandexPlaylistDetails
import io.github.audiz.saveEditorialShowcaseCache
import io.github.audiz.saveLocalPlaylists
import io.github.audiz.savePersonalPlaylistsCache
import io.github.audiz.saveUserPlaylistsCache
import io.github.audiz.deleteTrackFile
import io.github.audiz.localFileExists
import io.github.audiz.resolveLocalPath
import io.github.audiz.player.LocalTrackResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
    internal var onExternalTrackLiked: ((FullTrackInfo) -> Unit)? = null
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

    val activeDownloadProgress: PlaylistDownloadProgress?
        get() = playlistDownloader.activeDownloadProgress

    val lastDownloadReport: PlaylistDownloadReport?
        get() = playlistDownloader.lastDownloadReport

    fun dismissDownloadReport() = playlistDownloader.dismissDownloadReport()

    fun cancelPlaylistDownload() = playlistDownloader.cancelPlaylistDownload()

    val personalPlaylists = mutableStateListOf<PersonalPlaylistItemData>()
    var isPersonalPlaylistsLoading by mutableStateOf(false)
        private set

    val editorialCharts = mutableStateListOf<ChartCollection>()
    val editorialPlaylists = mutableStateListOf<PlaylistInfo>()
    val editorialNewReleases = mutableStateListOf<NewReleaseAlbum>()
    var isEditorialShowcaseLoading by mutableStateOf(false)
        private set
    private var editorialShowcaseJob: Job? = null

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

    val userPlaylists = mutableStateListOf<PlaylistInfo>()
    var isUserPlaylistsLoading by mutableStateOf(false)
        private set
    var currentOpenUserPlaylist by mutableStateOf<PlaylistInfo?>(null)

    val userPlaylistsTrackIds = mutableStateMapOf<Long, Set<String>>()

    val likedTrackIds = mutableStateSetOf<String>()

    val dislikedTrackIds = mutableStateSetOf<String>()

    internal val likedTracksStore = LikedTracksStore(
        scope = scope,
        getMusicStoragePath = getMusicStoragePath,
    )

    internal val hiddenRecommendationsStore = HiddenRecommendationsStore(
        scope = scope,
        getMusicStoragePath = getMusicStoragePath,
    )

    val likesRevision: Long
        get() = likedTracksStore.revision

    val totalLikedCount: Int
        get() {
            likedTracksStore.revision
            val storeCount = likedTracksStore.count
            val extraYmCount = likedTrackIds.count { id ->
                parseProviderTrackRef(id)?.provider == PROVIDER_YANDEX && likedTracksStore.findEntry(trackId = id) == null
            }
            return storeCount + extraYmCount
        }

    init {
        scope.launch {
            likedTracksStore.loadFromDisk()
            val storedYmIds = likedTracksStore.allProviderIds(PROVIDER_YANDEX)
            if (storedYmIds.isNotEmpty()) {
                likedTrackIds.addAll(storedYmIds)
            }
        }
        scope.launch {
            hiddenRecommendationsStore.loadFromDisk()
        }
    }

    suspend fun awaitLikedStoreLoaded() = likedTracksStore.awaitLoaded()

    suspend fun awaitHiddenStoreLoaded() = hiddenRecommendationsStore.awaitLoaded()

    fun isTrackHiddenLocally(track: FullTrackInfo): Boolean =
        hiddenRecommendationsStore.isTrackHidden(track)

    fun isArtistHiddenFromRecommendations(artistName: String?): Boolean =
        hiddenRecommendationsStore.isArtistHidden(artistName)

    fun isTrackOrArtistHidden(track: FullTrackInfo): Boolean =
        isTrackDisliked(track.id) || hiddenRecommendationsStore.isHiddenFromRecommendations(track)

    fun toggleHiddenTrack(track: FullTrackInfo, yandexTrackId: String? = null): Boolean {
        val nowHidden = hiddenRecommendationsStore.toggleHiddenTrack(track)
        val ymId = yandexTrackId ?: sequenceOf(track.id, track.realId)
            .filterNotNull()
            .firstOrNull { it.substringBefore(':').toLongOrNull()?.let { id -> id > 0 } == true }
        if (ymId != null && getAccessToken().isNotBlank() && isTrackDisliked(ymId) != nowHidden) {
            toggleDislike(ymId, track.albums.firstOrNull()?.id)
        }
        return nowHidden
    }

    fun toggleHiddenArtist(artistName: String): Boolean =
        hiddenRecommendationsStore.toggleHiddenArtist(artistName)

    internal fun getLikedTracksForList(): List<FullTrackInfo> {
        val allowYandex = getAccessToken().isNotBlank()
        val allowYouTube = isYouTubeEnabled()
        val allowSoundCloud = isSoundCloudEnabled()
        return likedTracksStore.allEntriesSortedNewestFirst().map { entry ->
            val artistForPath = entry.artist.split(",").firstOrNull()?.trim().orEmpty()
            val formattedTitle = LocalTrackResolver.formatTrackTitle(entry.title, entry.version)
            val localPath = downloadManager.getDownloadedTrackPath(artistForPath, formattedTitle)
                ?: downloadManager.getDownloadedTrackPath(entry.artist, formattedTitle)
                ?: downloadManager.getDownloadedTrackPath(entry.artist, entry.title)
            entry.toPlaybackTrackInfo(
                localFilePath = localPath,
                allowYandex = allowYandex,
                allowYouTube = allowYouTube,
                allowSoundCloud = allowSoundCloud,
                preferYandex = true,
            )
        }
    }

    fun loadPersonalPlaylists() {
        launchSafe {
            isPersonalPlaylistsLoading = true
            try {
                var loadedFromNetwork = false
                val token = getAccessToken()
                val storagePath = getMusicStoragePath()
                if (token.isNotBlank()) {
                    try {
                        val playlists = withContext(DispatcherIO) {
                            repository.getPersonalPlaylists()
                        }
                        if (playlists.isNotEmpty()) {
                            personalPlaylists.clear()
                            personalPlaylists.addAll(playlists)
                            loadedFromNetwork = true
                            AppLogger.d("PlaylistManager", "Загружено персональных плейлистов: ${playlists.size}")
                            withContext(DispatcherIO) {
                                savePersonalPlaylistsCache(storagePath, playlists)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLogger.e("PlaylistManager", "Ошибка загрузки персональных плейлистов: ${e.message}", e)
                    }
                }
                if (!loadedFromNetwork && personalPlaylists.isEmpty()) {
                    try {
                        val cached = withContext(DispatcherIO) {
                            loadPersonalPlaylistsCache(storagePath)
                        }
                        if (cached.isNotEmpty()) {
                            personalPlaylists.clear()
                            personalPlaylists.addAll(cached)
                            AppLogger.d("PlaylistManager", "Загружено персональных плейлистов из кеша: ${cached.size}")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLogger.e("PlaylistManager", "Ошибка загрузки персональных плейлистов из кеша: ${e.message}", e)
                    }
                }
            } finally {
                isPersonalPlaylistsLoading = false
            }
        }
    }

    fun loadEditorialShowcase(forceRefresh: Boolean = false) {
        if (!forceRefresh && editorialShowcaseJob?.isActive == true) return
        editorialShowcaseJob?.cancel()
        editorialShowcaseJob = launchSafe {
            isEditorialShowcaseLoading = true
            try {
                val storagePath = getMusicStoragePath()
                val isCurrentlyEmpty = editorialCharts.isEmpty() && editorialPlaylists.isEmpty() && editorialNewReleases.isEmpty()
                if (isCurrentlyEmpty) {
                    val cached = try {
                        withContext(DispatcherIO) { loadEditorialShowcaseCache(storagePath) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    if (cached != null && !cached.isEmpty) {
                        applyEditorialShowcase(cached)
                    }
                }

                try {
                    val showcase = withContext(DispatcherIO) {
                        repository.getEditorialShowcase()
                    }
                    if (!showcase.isEmpty) {
                        applyEditorialShowcase(showcase)
                        AppLogger.d("PlaylistManager", "Загружена витрина (чартов: ${showcase.charts.size}, плейлистов: ${showcase.newPlaylists.size}, релизов: ${showcase.newReleases.size})")
                        withContext(DispatcherIO) {
                            saveEditorialShowcaseCache(storagePath, showcase)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.e("PlaylistManager", "Ошибка загрузки витрины: ${e.message}", e)
                }
            } finally {
                isEditorialShowcaseLoading = false
            }
        }
    }

    private fun applyEditorialShowcase(showcase: EditorialShowcaseData) {
        if (showcase.charts.isNotEmpty()) {
            editorialCharts.clear()
            editorialCharts.addAll(showcase.charts)
        }
        if (showcase.newPlaylists.isNotEmpty()) {
            editorialPlaylists.clear()
            editorialPlaylists.addAll(showcase.newPlaylists)
        }
        if (showcase.newReleases.isNotEmpty()) {
            editorialNewReleases.clear()
            editorialNewReleases.addAll(showcase.newReleases)
        }
    }

    fun loadUserPlaylists() {
        launchSafe {
            isUserPlaylistsLoading = true
            var loadedFromNetwork = false
            val token = getAccessToken()
            val storagePath = getMusicStoragePath()
            if (token.isNotBlank()) {
                try {
                    val playlists = withContext(DispatcherIO) {
                        repository.getUserPlaylists()
                    }
                    if (playlists.isNotEmpty()) {
                        userPlaylists.clear()
                        userPlaylists.addAll(playlists)
                        loadedFromNetwork = true
                        AppLogger.d("PlaylistManager", "Загружено пользовательских плейлистов из Яндекса: ${playlists.size}")
                        withContext(DispatcherIO) {
                            saveUserPlaylistsCache(storagePath, playlists)
                        }
                        val listCopy = playlists.toList()
                        scope.launch(DispatcherIO) {
                            for (pl in listCopy) {
                                val kind = pl.kind ?: continue
                                if (!userPlaylistsTrackIds.containsKey(kind)) {
                                    try {
                                        val trackIds = repository.getPlaylistTrackIds(pl.uid, kind)
                                        val cleanIds = trackIds.map { it.substringBefore(":") }.toSet()
                                        withContext(Dispatchers.Main) {
                                            userPlaylistsTrackIds[kind] = cleanIds
                                            notifyPlaylistsChanged()
                                        }
                                        delay(250L)
                                    } catch (e: Throwable) {
                                        if (e is CancellationException) throw e
                                        // Игнорируем сбои отдельных плейлистов
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    AppLogger.e("PlaylistManager", "Ошибка загрузки пользовательских плейлистов: ${e.message}", e)
                }
            }
            if (!loadedFromNetwork && userPlaylists.isEmpty()) {
                try {
                    val cached = withContext(DispatcherIO) {
                        loadUserPlaylistsCache(storagePath)
                    }
                    if (cached.isNotEmpty()) {
                        userPlaylists.clear()
                        userPlaylists.addAll(cached)
                        AppLogger.d("PlaylistManager", "Загружено пользовательских плейлистов из кеша: ${cached.size}")
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    AppLogger.e("PlaylistManager", "Ошибка загрузки пользовательских плейлистов из кеша: ${e.message}", e)
                }
            }
            isUserPlaylistsLoading = false
        }
    }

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
            sourceKey = cleanSourceKey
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
        sourceKey: String? = null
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

    /**
     * 🗑️ Удалить локальный плейлист.
     * При [deleteDownloadedTracks] = true удаляет скачанные треки этого плейлиста с диска,
     * но СТРОГО только те, которые находятся в директории приложения (закачки),
     * исключая пользовательскую медиатеку и файлы, используемые в других локальных плейлистах.
     */
    fun deleteLocalPlaylist(playlistId: String, deleteDownloadedTracks: Boolean = true) {
        applyLocalPlaylistRemoval(
            playlistId = playlistId,
            deletePlaylist = true,
            deleteDownloadedTracks = deleteDownloadedTracks
        )
    }

    fun applyLocalPlaylistRemoval(
        playlistId: String,
        deletePlaylist: Boolean,
        deleteDownloadedTracks: Boolean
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
                updatedAt = currentTimeMillis()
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

                    // 🛡️ Защита: собираем пути треков остальных локальных плейлистов
                    val otherPlaylistsTracks = localPlaylists
                        .filter { it.id != playlistId }
                        .flatMap { it.trackPaths }
                        .mapNotNull { path ->
                            val clean = path.trim()
                                .removePrefix("local:")
                                .removePrefix("file://")
                                .removePrefix("file:")
                                .removeSurrounding("\"")
                                .removeSurrounding("'")
                            val res = resolveLocalPath(clean).replace('\\', '/')
                            if (res.isNotBlank()) res.lowercase() else null
                        }
                        .toSet()

                    var deletedFilesCount = 0

                    for (rawTrackPath in targetPlaylist.trackPaths.distinct()) {
                        try {
                            val cleanTrack = rawTrackPath.trim()
                                .removePrefix("local:")
                                .removePrefix("file://")
                                .removePrefix("file:")
                                .removeSurrounding("\"")
                                .removeSurrounding("'")

                            val resolved = resolveLocalPath(cleanTrack).replace('\\', '/')

                            val candidatePath = when {
                                localFileExists(resolved) -> resolved
                                localFileExists("$normalizedStorage/$cleanTrack") -> "$normalizedStorage/$cleanTrack"
                                else -> null
                            }

                            if (candidatePath != null) {
                                val normCandidate = resolveLocalPath(candidatePath).replace('\\', '/')

                                // 🔒 КРИТИЧЕСКАЯ ЗАЩИТА:
                                // Файл удаляется ТОЛЬКО если он расположен внутри папки закачек приложения!
                                // Файлы из внешней медиатеки пользователя (папки устройства, личная музыка) НИКОГДА не удаляются.
                                val isInsideAppStorage = normCandidate.startsWith("$normalizedStorage/", ignoreCase = true) ||
                                        normCandidate.startsWith("$normalizedStorage\\", ignoreCase = true)

                                // Также не удаляем файл, если он используется в другом оставшемся плейлисте
                                val isUsedInAnotherPlaylist = normCandidate.lowercase() in otherPlaylistsTracks

                                if (isInsideAppStorage && !isUsedInAnotherPlaylist) {
                                    val deleted = deleteTrackFile(
                                        basePath = normalizedStorage,
                                        artist = "",
                                        trackTitle = "",
                                        localFilePath = normCandidate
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

    /**
     * 🎵 Добавить трек в локальный плейлист.
     * ⚡ Если трек еще не скачан на диск — автоматически скачивает его!
     */
    fun addTrackToLocalPlaylist(playlistId: String, track: FullTrackInfo, onComplete: ((Boolean) -> Unit)? = null) {
        val idx = localPlaylists.indexOfFirst { it.id == playlistId }
        if (idx < 0) {
            onComplete?.invoke(false)
            return
        }
        val playlist = localPlaylists[idx]

        launchSafe {
            onStatusMessage("⏳ Добавление в '${playlist.title}': ${track.title}...")
            val artist = track.artists.firstOrNull()?.name ?: "Unknown Artist"
            val path = downloadManager.ensureTrackFile(
                trackId = track.id,
                trackTitle = track.title,
                artistName = artist,
                albumTitle = track.albums.firstOrNull()?.title,
                year = track.albums.firstOrNull()?.year?.toString(),
                coverUri = track.coverUri,
                version = track.version
            )
            if (path == null) {
                onStatusMessage("❌ Не удалось сохранить трек на диск")
                onComplete?.invoke(false)
                return@launchSafe
            }

            if (!playlist.trackPaths.contains(path)) {
                val updated = playlist.copy(
                    trackPaths = playlist.trackPaths + path,
                    updatedAt = currentTimeMillis()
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
        onTrackRemoved: ((String) -> Unit)? = null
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
        onTrackRemoved: ((String) -> Unit)? = null
    ) {
        val idx = localPlaylists.indexOfFirst { it.id == playlistId }
        if (idx < 0) return
        val playlist = localPlaylists[idx]
        val cleanPath = (track.realId ?: track.id).removePrefix("local:")
        val rawId = track.id.removePrefix("local:")
        val artist = track.artists.firstOrNull()?.name ?: ""
        val downloadedPath = downloadManager.getDownloadedTrackPath(artist, track.title)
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

    internal fun yandexPlaylistsContaining(trackId: String): List<PlaylistInfo> {
        val cleanId = trackId.substringBefore(':')
        return userPlaylists.filter { playlist ->
            val ids = playlist.kind?.let(userPlaylistsTrackIds::get)
            ids != null && (cleanId in ids || trackId in ids)
        }
    }

    fun createYandexPlaylist(title: String, onComplete: ((PlaylistInfo?) -> Unit)? = null) {
        val cleanTitle = title.trim().ifBlank { "Новый плейлист" }
        launchSafe {
            onStatusMessage("⏳ Создание плейлиста '$cleanTitle' в Яндекс Музыке...")
            val created = repository.createPlaylist(cleanTitle)
            if (created != null) {
                userPlaylists.add(0, created)
                val storagePath = getMusicStoragePath()
                withContext(DispatcherIO) {
                    saveUserPlaylistsCache(storagePath, userPlaylists.toList())
                }
                onStatusMessage("✅ Создан плейлист Яндекс '$cleanTitle'")
                onComplete?.invoke(created)
            } else {
                onStatusMessage("❌ Не удалось создать плейлист в аккаунте")
                onComplete?.invoke(null)
            }
        }
    }

    fun renameYandexPlaylist(playlist: PlaylistInfo, newTitle: String, onComplete: ((Boolean) -> Unit)? = null) {
        val kind = playlist.kind
        if (kind == null) {
            onStatusMessage("❌ Невозможно переименовать данный плейлист (нет kind)")
            onComplete?.invoke(false)
            return
        }
        val cleanTitle = newTitle.trim().ifBlank { playlist.title }
        if (cleanTitle == playlist.title) {
            onComplete?.invoke(true)
            return
        }
        launchSafe {
            onStatusMessage("⏳ Переименование плейлиста в '$cleanTitle'...")
            val updated = repository.renamePlaylist(kind, cleanTitle, playlist.uid)
            if (updated != null) {
                val idx = userPlaylists.indexOfFirst { it.kind == kind }
                val merged = playlist.copy(
                    title = updated.title.ifBlank { cleanTitle },
                    trackCount = if (updated.trackCount > 0) updated.trackCount else playlist.trackCount,
                    coverUri = updated.coverUri ?: playlist.coverUri,
                    description = updated.description ?: playlist.description,
                    revision = if ((updated.revision ?: 0) > 0) updated.revision else playlist.revision
                )
                if (idx >= 0) {
                    userPlaylists[idx] = merged
                }
                val storagePath = getMusicStoragePath()
                withContext(DispatcherIO) {
                    saveUserPlaylistsCache(storagePath, userPlaylists.toList())
                }
                if (currentOpenUserPlaylist?.kind == kind) {
                    currentOpenUserPlaylist = merged
                }
                onStatusMessage("✅ Плейлист переименован в '$cleanTitle'")
                onComplete?.invoke(true)
            } else {
                onStatusMessage("❌ Не удалось переименовать плейлист в Яндекс Музыке")
                onComplete?.invoke(false)
            }
        }
    }

    fun addTrackToYandexPlaylist(playlist: PlaylistInfo, track: FullTrackInfo, onComplete: ((Boolean) -> Unit)? = null) {
        val kind = playlist.kind
        if (kind == null || kind <= 0L) {
            onStatusMessage("❌ Некорректный идентификатор плейлиста")
            onComplete?.invoke(false)
            return
        }

        launchSafe {
            onStatusMessage("⏳ Добавление в плейлист '${playlist.title}': ${track.title}...")

            var cleanTrackId = (track.realId?.ifBlank { null } ?: track.id).removePrefix("local:")
            var albumId = track.albums.firstOrNull()?.id

            if (cleanTrackId.contains(":")) {
                val parts = cleanTrackId.split(":")
                cleanTrackId = parts[0]
                if (albumId == null || albumId <= 0L) {
                    albumId = parts.getOrNull(1)?.toLongOrNull()
                }
            }

            if (cleanTrackId.contains("/") || cleanTrackId.contains("\\") || cleanTrackId.toLongOrNull() == null) {
                try {
                    val query = "${track.artists.firstOrNull()?.name ?: ""} ${track.title}".trim()
                    if (query.isNotBlank()) {
                        val searchResp = repository.searchInstant(query)
                        val foundTrack = searchResp.items.firstOrNull { it.type == "track" }?.track
                        if (foundTrack != null) {
                            cleanTrackId = foundTrack.id
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.e("PlaylistManager", "Ошибка сопоставления локального трека в Яндекс Музыке: ${e.message}", e)
                }
            }

            if (cleanTrackId.toLongOrNull() == null) {
                onStatusMessage("❌ Трек не найден в каталоге Яндекс Музыки")
                onComplete?.invoke(false)
                return@launchSafe
            }

            val success = repository.addTrackToPlaylist(kind, cleanTrackId, albumId)
            if (success) {
                onStatusMessage("✅ Добавлено в плейлист Яндекс: ${track.title}")
                val rawTrackId = track.id.removePrefix("local:").substringBefore(":")
                val currentIds = userPlaylistsTrackIds[kind] ?: emptySet()
                userPlaylistsTrackIds[kind] = currentIds + cleanTrackId + rawTrackId
                notifyPlaylistsChanged()
                val idx = userPlaylists.indexOfFirst { it.kind == kind }
                if (idx >= 0) {
                    val cur = userPlaylists[idx]
                    userPlaylists[idx] = cur.copy(trackCount = cur.trackCount + 1)
                    val storagePath = getMusicStoragePath()
                    withContext(DispatcherIO) {
                        saveUserPlaylistsCache(storagePath, userPlaylists.toList())
                    }
                }
                onComplete?.invoke(true)
            } else {
                onStatusMessage("❌ Ошибка добавления трека в плейлист Яндекс")
                onComplete?.invoke(false)
            }
        }
    }

    fun removeTrackFromYandexPlaylist(
        playlist: PlaylistInfo,
        track: FullTrackInfo,
        onTrackRemoved: ((String) -> Unit)? = null,
        onComplete: ((Boolean) -> Unit)? = null
    ): Job? {
        val kind = playlist.kind
        if (kind == null || kind <= 0L) {
            onStatusMessage("❌ Некорректный идентификатор плейлиста")
            onComplete?.invoke(false)
            return null
        }

        return launchSafe {
            onStatusMessage("⏳ Удаление из плейлиста '${playlist.title}': ${track.title}...")
            var cleanTrackId = (track.realId?.ifBlank { null } ?: track.id).removePrefix("local:").substringBefore(":")

            if (cleanTrackId.contains("/") || cleanTrackId.contains("\\") || cleanTrackId.toLongOrNull() == null) {
                try {
                    val query = "${track.artists.firstOrNull()?.name ?: ""} ${track.title}".trim()
                    if (query.isNotBlank()) {
                        val searchResp = repository.searchInstant(query)
                        val foundTrack = searchResp.items.firstOrNull { it.type == "track" }?.track
                        if (foundTrack != null) {
                            cleanTrackId = foundTrack.id
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.e("PlaylistManager", "Ошибка сопоставления трека при удалении: ${e.message}", e)
                }
            }

            val success = withContext(DispatcherIO) { repository.removeTrackFromPlaylist(kind, cleanTrackId) }
            if (success) {
                onStatusMessage("✅ Удалено из плейлиста '${playlist.title}': ${track.title}")
                val rawTrackId = track.id.removePrefix("local:").substringBefore(":")
                val currentIds = userPlaylistsTrackIds[kind] ?: emptySet()
                userPlaylistsTrackIds[kind] = currentIds - cleanTrackId - rawTrackId
                notifyPlaylistsChanged()
                val idx = userPlaylists.indexOfFirst { it.kind == kind }
                if (idx >= 0) {
                    val cur = userPlaylists[idx]
                    val newCount = (cur.trackCount - 1).coerceAtLeast(0)
                    userPlaylists[idx] = cur.copy(trackCount = newCount)
                    val storagePath = getMusicStoragePath()
                    withContext(DispatcherIO) {
                        saveUserPlaylistsCache(storagePath, userPlaylists.toList())
                    }
                }
                onTrackRemoved?.invoke(cleanTrackId)
                onComplete?.invoke(true)
            } else {
                onStatusMessage("❌ Ошибка удаления трека из плейлиста Яндекс")
                onComplete?.invoke(false)
            }
        }
    }

    suspend fun loadYandexPlaylistDetails(playlist: PlaylistInfo): YandexPlaylistDetails? {
        val kind = playlist.kind ?: return null
        val uid = if (playlist.uid > 0L) playlist.uid else (repository.getAccountUid()?.toLongOrNull() ?: 0L)
        val details = repository.getPlaylistDetails(uid, kind)
        if (details != null) {
            val ids = details.tracks.map { it.id.substringBefore(":") }.toSet()
            val current = userPlaylistsTrackIds[kind] ?: emptySet()
            userPlaylistsTrackIds[kind] = current + ids
            notifyPlaylistsChanged()
        }
        return details
    }

    fun isTrackInLocalPlaylist(playlist: LocalPlaylist, track: FullTrackInfo): Boolean {
        val cleanPath = (track.realId ?: track.id).removePrefix("local:")
        val rawId = track.id.removePrefix("local:")

        // 1. Быстрая проверка по памяти (ID и пути) без обращения к диску!
        if (playlist.trackPaths.any { path ->
            path == cleanPath ||
            path == rawId ||
            path == track.id ||
            (cleanPath.isNotBlank() && path.endsWith(cleanPath))
        }) {
            return true
        }

        // 2. Только если по ID не совпало — проверяем совпадение со скачанным файлом
        val artist = track.artists.firstOrNull()?.name ?: ""
        val downloadedPath = downloadManager.getDownloadedTrackPath(artist, track.title)
        return downloadedPath != null && playlist.trackPaths.contains(downloadedPath)
    }

    fun isTrackInAnyPlaylist(track: FullTrackInfo): Boolean {
        if (!io.github.audiz.external.isExternalTrackId(track.id)) {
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
        val artist = track.artists.firstOrNull()?.name ?: ""
        val downloadedPath = downloadManager.getDownloadedTrackPath(artist, track.title)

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

    private fun extractNumericFallbackId(rawId: String): String? {
        val candidate = rawId.trim().removePrefix("local:").substringBefore(":")
        return candidate.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun isIdInSet(set: MutableSet<String>, rawId: String): Boolean {
        val canonical = normalizeCanonicalTrackId(rawId)
        val numeric = extractNumericFallbackId(rawId)
        if (set.contains(rawId) || (canonical.isNotEmpty() && set.contains(canonical)) || (numeric != null && set.contains(numeric))) {
            return true
        }
        val matched = set.firstOrNull { entry ->
            val entryCanonical = normalizeCanonicalTrackId(entry)
            (canonical.isNotEmpty() && entryCanonical == canonical) ||
                (numeric != null && extractNumericFallbackId(entry) == numeric)
        }
        if (matched != null) {
            if (numeric != null) set.add(numeric) else if (canonical.isNotEmpty()) set.add(canonical)
            return true
        }
        return false
    }

    private fun removeIdFromSet(set: MutableSet<String>, rawId: String) {
        val canonical = normalizeCanonicalTrackId(rawId)
        val numeric = extractNumericFallbackId(rawId)
        set.remove(rawId)
        if (canonical.isNotEmpty()) set.remove(canonical)
        if (numeric != null) set.remove(numeric)
        val legacy = set.filter { entry ->
            val entryCanonical = normalizeCanonicalTrackId(entry)
            (canonical.isNotEmpty() && entryCanonical == canonical) ||
                (numeric != null && extractNumericFallbackId(entry) == numeric)
        }
        if (legacy.isNotEmpty()) {
            set.removeAll(legacy)
        }
    }

    private fun restoreIdToSet(set: MutableSet<String>, rawId: String) {
        val clean = extractNumericFallbackId(rawId) ?: normalizeCanonicalTrackId(rawId)
        if (clean.isNotEmpty()) set.add(clean)
    }

    private fun removeStoreEntryIdsFromLiked(entry: LikedTrackEntry?) {
        if (entry == null) return
        for ((provider, id) in entry.sourceIds) {
            removeIdFromSet(likedTrackIds, if (provider == PROVIDER_YANDEX) id else "$provider:$id")
        }
    }

    fun isTrackLiked(track: FullTrackInfo): Boolean {
        likedTracksStore.revision
        if (likedTracksStore.isLiked(track)) return true
        return isIdInSet(likedTrackIds, track.id) || (track.realId != null && isIdInSet(likedTrackIds, track.realId!!))
    }

    fun isTrackLiked(
        trackId: String?,
        title: String? = null,
        artist: String? = null,
        artists: List<String> = emptyList(),
        version: String? = null,
    ): Boolean {
        likedTracksStore.revision
        if (likedTracksStore.isLiked(trackId = trackId, title = title, artist = artist, artists = artists, version = version)) {
            return true
        }
        if (trackId.isNullOrBlank()) return false
        return isIdInSet(likedTrackIds, trackId)
    }

    fun isTrackDisliked(trackId: String?): Boolean {
        if (trackId.isNullOrBlank()) return false
        return isIdInSet(dislikedTrackIds, trackId)
    }

    fun syncLikedTrackIds() {
        if (getAccessToken().isBlank()) return
        launchSafe {
            try {
                likedTracksStore.loadFromDisk()
                val ids = withContext(DispatcherIO) {
                    val uuid = repository.getLikesPlaylistUuid()
                    repository.getPlaylistTrackIdsByUuid(uuid)
                }
                val cleanYmIds = ids.map { normalizeCanonicalTrackId(it) }.filter { it.isNotBlank() }
                val nonYandexLiked = likedTrackIds.filter { id ->
                    parseProviderTrackRef(id)?.let { it.provider != PROVIDER_YANDEX } == true
                }
                likedTrackIds.clear()
                likedTrackIds.addAll(cleanYmIds)
                likedTrackIds.addAll(nonYandexLiked)

                val missingForStore = cleanYmIds.filter { ymId ->
                    likedTracksStore.findEntry(trackId = ymId) == null
                }
                if (missingForStore.isNotEmpty()) {
                    val fetchedEntries = withContext(DispatcherIO) {
                        val collected = mutableListOf<LikedTrackEntry>()
                        for (chunk in missingForStore.chunked(50)) {
                            ensureActive()
                            try {
                                val resp = repository.getTracksDetails(chunk)
                                resp.result.mapTo(collected) { it.toLikedTrackEntry() }
                            } catch (e: Throwable) {
                                if (e is CancellationException) throw e
                                AppLogger.w("PlaylistManager", "Не удалось дозагрузить детали лайков (${chunk.size}): ${e.message}")
                            }
                        }
                        collected
                    }
                    if (fetchedEntries.isNotEmpty()) {
                        likedTracksStore.mergeSyncedEntries(fetchedEntries)
                    }
                }
                AppLogger.d("PlaylistManager", "Синхронизировано ${likedTrackIds.size} лайков (реестр: ${likedTracksStore.count})")
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLogger.e("PlaylistManager", "Ошибка синхронизации лайкнутых треков: ${e.message}", e)
            }
        }
    }

    fun toggleLikeTrack(track: FullTrackInfo) {
        val targetId = track.realId?.takeIf { it.isNotBlank() && !isLocalTrackId(it) }
            ?: track.id.takeIf { it.isNotBlank() }
            ?: return
        val albumId = track.albums.firstOrNull()?.id
        val candidateEntry = track.toLikedTrackEntry(likedAt = currentTimeMillis())
        toggleLikeInternal(
            trackId = targetId,
            albumId = albumId,
            rawTrack = track,
            candidateEntry = candidateEntry,
        )
    }

    /**
     * Переключить лайк для трека (оптимистичное обновление + компактный реестр + синхронизация с сервером)
     */
    fun toggleLike(
        trackId: String,
        albumId: Long? = null,
        title: String? = null,
        artist: String? = null,
        artists: List<String> = emptyList(),
        coverUri: String? = null,
        durationMs: Long = 0L,
        version: String? = null,
    ) {
        val cleanTitle = title?.trim().orEmpty()
        val candidateEntry = if (cleanTitle.isNotEmpty()) {
            val allArtists = if (artists.isNotEmpty()) artists else listOfNotNull(artist?.trim()?.takeIf { it.isNotEmpty() })
            val track = FullTrackInfo(
                id = trackId,
                title = cleanTitle,
                version = version,
                durationMs = durationMs,
                artists = allArtists.map { io.github.audiz.models.FullArtistInfo(0L, it) },
                coverUri = coverUri,
            )
            track.toLikedTrackEntry(likedAt = currentTimeMillis())
        } else null
        toggleLikeInternal(
            trackId = trackId,
            albumId = albumId,
            rawTrack = null,
            candidateEntry = candidateEntry,
            lookupTitle = cleanTitle.takeIf { it.isNotEmpty() },
            lookupArtist = artist,
            lookupArtists = artists,
            lookupVersion = version,
        )
    }

    private fun toggleLikeInternal(
        trackId: String,
        albumId: Long?,
        rawTrack: FullTrackInfo?,
        candidateEntry: LikedTrackEntry?,
        lookupTitle: String? = rawTrack?.title,
        lookupArtist: String? = rawTrack?.artists?.joinToString(", ") { it.name },
        lookupArtists: List<String> = rawTrack?.artists?.map { it.name }.orEmpty(),
        lookupVersion: String? = rawTrack?.version,
    ) {
        val cleanTrackId = extractNumericFallbackId(trackId) ?: normalizeCanonicalTrackId(trackId)
        val parsedAlbumId = trackId.removePrefix("local:").substringAfter(":", "").toLongOrNull()
        val finalAlbumId = albumId ?: parsedAlbumId
        val trackKey = if (finalAlbumId != null && finalAlbumId > 0) "$cleanTrackId:$finalAlbumId" else cleanTrackId

        val wasLiked = if (rawTrack != null) {
            isTrackLiked(rawTrack)
        } else {
            isTrackLiked(trackId, lookupTitle, lookupArtist, lookupArtists, lookupVersion)
        }
        val wasDisliked = isTrackDisliked(trackId)
        var removedStoreEntry: LikedTrackEntry? = null
        var addedStoreEntry: LikedTrackEntry? = null

        if (wasLiked) {
            removeIdFromSet(likedTrackIds, trackId)
            removedStoreEntry = likedTracksStore.unlike(
                trackId = trackId,
                realId = rawTrack?.realId,
                title = lookupTitle,
                artist = lookupArtist,
                artists = lookupArtists,
                version = lookupVersion,
            )
            removeStoreEntryIdsFromLiked(removedStoreEntry)
            AppLogger.d("PlaylistManager", "Трек $cleanTrackId удалён из лайков")
        } else {
            restoreIdToSet(likedTrackIds, trackId)
            if (candidateEntry != null) {
                addedStoreEntry = likedTracksStore.likeEntry(candidateEntry)
            }
            AppLogger.d("PlaylistManager", "Трек $cleanTrackId добавлен в лайки")
            if (wasDisliked) {
                removeIdFromSet(dislikedTrackIds, trackId)
                AppLogger.d("PlaylistManager", "Трек $cleanTrackId удалён из дизлайков из-за лайка")
            }
        }

        if (!wasLiked && io.github.audiz.external.isExternalTrackId(trackId)) {
            val externalTrack = rawTrack ?: candidateEntry?.toPlaybackTrackInfo(
                allowYandex = false,
                allowYouTube = true,
                allowSoundCloud = true,
                preferYandex = false,
            )?.copy(id = trackId)
            if (externalTrack != null && externalTrack.title.isNotBlank()) {
                onExternalTrackLiked?.invoke(externalTrack)
            }
            return
        }

        if (getAccessToken().isBlank()) return

        val ymRef = if (isLocalTrackId(trackId) || io.github.audiz.external.isExternalTrackId(trackId)) {
            null
        } else {
            parseProviderTrackRef(trackId)?.takeIf { it.provider == PROVIDER_YANDEX }
        }
        val linkedYmId = if (wasLiked) {
            ymRef?.id ?: removedStoreEntry?.sourceIds?.get(PROVIDER_YANDEX)?.takeIf { it.isNotBlank() }
        } else {
            ymRef?.id
        }
        if (linkedYmId.isNullOrBlank()) return

        val effectiveTrackKey = if (ymRef != null) trackKey else linkedYmId

        launchSafe {
            if (wasLiked) {
                val success = repository.unlikeTrack(effectiveTrackKey)
                if (!success) {
                    restoreIdToSet(likedTrackIds, trackId)
                    restoreIdToSet(likedTrackIds, linkedYmId)
                    if (removedStoreEntry != null) {
                        likedTracksStore.likeEntry(removedStoreEntry)
                    }
                    AppLogger.e("PlaylistManager", "❌ Ошибка изменения статуса лайка на сервере для $effectiveTrackKey, состояние откатано")
                } else {
                    AppLogger.i("PlaylistManager", "✅ Статус лайка для $effectiveTrackKey успешно обновлен на сервере")
                }
            } else {
                if (wasDisliked) {
                    repository.undislikeTrack(effectiveTrackKey)
                }
                val success = repository.likeTrack(effectiveTrackKey)
                if (!success) {
                    removeIdFromSet(likedTrackIds, trackId)
                    if (addedStoreEntry != null) {
                        likedTracksStore.unlike(
                            trackId = trackId,
                            title = addedStoreEntry.title,
                            artist = addedStoreEntry.artist,
                            version = addedStoreEntry.version,
                        )
                    }
                    if (wasDisliked) {
                        restoreIdToSet(dislikedTrackIds, trackId)
                    }
                    AppLogger.e("PlaylistManager", "❌ Ошибка изменения статуса лайка на сервере для $effectiveTrackKey, состояние откатано")
                } else {
                    AppLogger.i("PlaylistManager", "✅ Статус лайка для $effectiveTrackKey успешно обновлен на сервере")
                    if (addedStoreEntry == null && likedTracksStore.findEntry(trackId = linkedYmId) == null) {
                        val fetched = withContext(DispatcherIO) {
                            try {
                                repository.getTracksDetails(listOf(linkedYmId)).result.firstOrNull()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                null
                            }
                        }
                        if (fetched != null) {
                            likedTracksStore.like(fetched)
                        }
                    }
                }
            }
        }
    }

    /**
     * Переключить дизлайк для трека (оптимистичное обновление + запрос на сервер)
     */
    fun toggleDislike(trackId: String, albumId: Long? = null, onDisliked: (() -> Unit)? = null) {
        val cleanTrackId = extractNumericFallbackId(trackId) ?: normalizeCanonicalTrackId(trackId)
        val parsedAlbumId = trackId.removePrefix("local:").substringAfter(":", "").toLongOrNull()
        val finalAlbumId = albumId ?: parsedAlbumId
        val trackKey = if (finalAlbumId != null && finalAlbumId > 0) "$cleanTrackId:$finalAlbumId" else cleanTrackId

        val wasDisliked = isTrackDisliked(trackId)
        val wasLiked = isTrackLiked(trackId)
        var removedLikeEntry: LikedTrackEntry? = null

        if (wasDisliked) {
            removeIdFromSet(dislikedTrackIds, trackId)
            AppLogger.d("PlaylistManager", "Трек $cleanTrackId удален из дизлайков (локально)")
        } else {
            restoreIdToSet(dislikedTrackIds, trackId)
            AppLogger.d("PlaylistManager", "Трек $cleanTrackId добавлен в дизлайки (локально)")
            if (wasLiked) {
                removeIdFromSet(likedTrackIds, trackId)
                removedLikeEntry = likedTracksStore.unlike(trackId = trackId)
                AppLogger.d("PlaylistManager", "Трек $cleanTrackId удален из лайков из-за дизлайка")
            }
        }

        if (!isLocalTrackId(trackId) && !io.github.audiz.external.isExternalTrackId(trackId) && getAccessToken().isNotBlank()) {
            launchSafe {
                if (wasDisliked) {
                    val success = repository.undislikeTrack(trackKey)
                    if (!success) {
                        restoreIdToSet(dislikedTrackIds, trackId)
                        AppLogger.e("PlaylistManager", "❌ Ошибка снятия дизлайка на сервере для $trackKey, состояние откатано")
                    } else {
                        AppLogger.i("PlaylistManager", "✅ Статус дизлайка для $trackKey успешно обновлен на сервере (снят)")
                    }
                } else {
                    if (wasLiked) {
                        repository.unlikeTrack(trackKey)
                    }
                    val success = repository.dislikeTrack(trackKey)
                    if (!success) {
                        removeIdFromSet(dislikedTrackIds, trackId)
                        if (wasLiked) {
                            restoreIdToSet(likedTrackIds, trackId)
                            if (removedLikeEntry != null) likedTracksStore.likeEntry(removedLikeEntry)
                        }
                        AppLogger.e("PlaylistManager", "❌ Ошибка добавления дизлайка на сервере для $trackKey, состояние откатано")
                    } else {
                        AppLogger.i("PlaylistManager", "✅ Дизлайк для $trackKey успешно отправлен на сервер")
                    }
                }
            }
        }

        if (!wasDisliked) {
            onDisliked?.invoke()
        }
    }

    /**
     * Всегда поставить дизлайк треку (если еще не стоит) и вызвать onDisliked (например, переключение на следующий)
     */
    fun dislikeTrack(trackId: String, albumId: Long? = null, onDisliked: (() -> Unit)? = null) {
        val cleanTrackId = extractNumericFallbackId(trackId) ?: normalizeCanonicalTrackId(trackId)
        val finalAlbumId = albumId ?: trackId.removePrefix("local:").substringAfter(":", "").toLongOrNull()
        val trackKey = if (finalAlbumId != null && finalAlbumId > 0) "$cleanTrackId:$finalAlbumId" else cleanTrackId

        val wasDisliked = isTrackDisliked(trackId)
        val wasLiked = isTrackLiked(trackId)
        var removedLikeEntry: LikedTrackEntry? = null

        if (!wasDisliked) {
            restoreIdToSet(dislikedTrackIds, trackId)
            AppLogger.d("PlaylistManager", "Трек $cleanTrackId добавлен в дизлайки")
            if (wasLiked) {
                removeIdFromSet(likedTrackIds, trackId)
                removedLikeEntry = likedTracksStore.unlike(trackId = trackId)
            }

            if (!isLocalTrackId(trackId) && !io.github.audiz.external.isExternalTrackId(trackId) && getAccessToken().isNotBlank()) {
                launchSafe {
                    if (wasLiked) {
                        repository.unlikeTrack(trackKey)
                    }
                    val success = repository.dislikeTrack(trackKey)
                    if (!success) {
                        removeIdFromSet(dislikedTrackIds, trackId)
                        if (wasLiked) {
                            restoreIdToSet(likedTrackIds, trackId)
                            if (removedLikeEntry != null) likedTracksStore.likeEntry(removedLikeEntry)
                        }
                        AppLogger.e("PlaylistManager", "❌ Ошибка добавления дизлайка на сервере для $trackKey, состояние откатано")
                    } else {
                        AppLogger.i("PlaylistManager", "✅ Дизлайк для $trackKey успешно отправлен на сервер")
                    }
                }
            }
        }

        onDisliked?.invoke()
    }
}
