package io.github.audiz.search

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DeepLinkHandler
import io.github.audiz.DispatcherIO
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.api.MusicRepository
import io.github.audiz.local.LocalMediaManager
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.LocalSourceType
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.SearchResults
import io.github.audiz.models.TypedResult
import io.github.audiz.models.toTrackInfo
import io.github.audiz.scanDownloadedTracks
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

enum class SearchSource {
    YANDEX,
    SOUNDCLOUD,
    YOUTUBE,
    LOCAL,
}

class SearchCoordinator(
    private val repository: MusicRepository,
    private val localMediaManager: LocalMediaManager,
    private val launchSafe: (suspend CoroutineScope.() -> Unit) -> Job,
    private val getMusicStoragePath: () -> String,
    private val getAccessToken: () -> String,
    private val getLocalPlaylistsSnapshot: () -> List<LocalPlaylist>,
    private val getUserPlaylistsSnapshot: () -> List<PlaylistInfo>,
    private val getUserPlaylistTrackIdsSnapshot: () -> Map<Long, Set<String>>,
    private val onPlayExternalTrackId: (String) -> Unit,
    private val onError: (String?) -> Unit,
    private val onSearchCleared: () -> Unit,
    private val isYouTubeEnabled: () -> Boolean = { false },
    private val isSoundCloudEnabled: () -> Boolean = { false },
) {
    var searchQuery by mutableStateOf("")
    var activeSearchQuery by mutableStateOf<String?>(null)
        private set
    var searchSource by mutableStateOf(SearchSource.YANDEX)
        private set
    var searchResult by mutableStateOf<SearchResults?>(null)
        private set

    private fun resolveAllowedSource(source: SearchSource): SearchSource = when (source) {
        SearchSource.YOUTUBE -> if (isYouTubeEnabled()) source else SearchSource.YANDEX
        SearchSource.SOUNDCLOUD -> if (isSoundCloudEnabled()) source else SearchSource.YANDEX
        SearchSource.YANDEX, SearchSource.LOCAL -> source
    }

    fun selectSearchSource(source: SearchSource) {
        val allowed = resolveAllowedSource(source)
        if (searchSource == allowed) return
        searchSource = allowed
        if (searchQuery.isNotBlank()) {
            performSearch(force = true)
        }
    }

    private var searchJob: Job? = null
    private var cachedLocalTracks: List<FullTrackInfo> = emptyList()
    private var cachedLocalTracksKey: String = ""
    private var cachedLocalTracksVersion: Long = -1L
    private val localTracksLock = Any()

    fun getCachedLocalTracks(): List<FullTrackInfo> {
        val storagePath = getMusicStoragePath().trim()
        val sourcesSnapshot = localMediaManager.customSources.toList()
        val currentVersion = LocalTrackResolver.globalCacheVersion
        val currentKey = buildString {
            append(storagePath).append(";")
            for (src in sourcesSnapshot) {
                append(src.id).append(":").append(src.path).append(";")
            }
        }

        synchronized(localTracksLock) {
            if (cachedLocalTracksVersion == currentVersion && cachedLocalTracksKey == currentKey && cachedLocalTracks.isNotEmpty()) {
                return cachedLocalTracks
            }

            val allTracks = mutableListOf<FullTrackInfo>()
            val scannedFolders = mutableSetOf<String>()

            for (src in sourcesSnapshot) {
                try {
                    when (src.type) {
                        LocalSourceType.FOLDER -> {
                            val cleanPath = src.path.trim().replace('\\', '/')
                            if (cleanPath.isNotBlank() && scannedFolders.add(cleanPath)) {
                                allTracks.addAll(scanDownloadedTracks(cleanPath))
                            }
                        }
                        LocalSourceType.SINGLE_FILE,
                        LocalSourceType.PLAYLIST_FILE -> {
                            allTracks.addAll(localMediaManager.getTracksForSource(src))
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.e("SearchCoordinator", "Ошибка сканирования источника '${src.name}': ${e.message}")
                }
            }

            val cleanStorage = storagePath.replace('\\', '/')
            if (cleanStorage.isNotBlank()) {
                val alreadyCovered = scannedFolders.any { folder ->
                    cleanStorage == folder || cleanStorage.startsWith(folder.trimEnd('/') + "/")
                }
                if (!alreadyCovered && scannedFolders.add(cleanStorage)) {
                    try {
                        allTracks.addAll(scanDownloadedTracks(cleanStorage))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.e("SearchCoordinator", "Ошибка сканирования storagePath: ${e.message}")
                    }
                }
            }

            val deduplicated = allTracks.distinctBy { it.realId ?: it.id }
            cachedLocalTracks = deduplicated
            cachedLocalTracksKey = currentKey
            cachedLocalTracksVersion = currentVersion
            return deduplicated
        }
    }

    fun getSearchSuggestions(query: String): Flow<List<SearchSuggestion>> {
        val localPlaylistsSnapshot = getLocalPlaylistsSnapshot()
        val userPlaylistsSnapshot = getUserPlaylistsSnapshot()
        val userPlaylistTrackIdsSnapshot = getUserPlaylistTrackIdsSnapshot()
        val accessToken = getAccessToken()
        val targetSource = resolveAllowedSource(searchSource)
        return flow {
            val text = query.trim()
            if (text.isEmpty() || DeepLinkHandler.extractTrackId(text) != null) return@flow
            if (targetSource == SearchSource.SOUNDCLOUD || targetSource == SearchSource.YOUTUBE) {
                emit(emptyList())
                return@flow
            }

            val playlistIndex = PlaylistTrackIndex(
                localPlaylists = localPlaylistsSnapshot,
                userPlaylists = userPlaylistsSnapshot,
                userPlaylistsTrackIds = userPlaylistTrackIdsSnapshot,
            )

            if (targetSource == SearchSource.LOCAL) {
                emit(buildSearchSuggestions(text, emptyList(), getCachedLocalTracks(), playlistIndex))
                return@flow
            }

            if (accessToken.isNotBlank()) {
                val onlineResults = try {
                    repository.searchSuggestions(text).items
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@flow
                }
                if (onlineResults.isNotEmpty()) {
                    emit(buildSearchSuggestions(text, onlineResults, emptyList(), playlistIndex))
                }
            }
        }.flowOn(DispatcherIO)
    }

    fun performSearch(force: Boolean = false) {
        val query = searchQuery.trim()
        if (query.isBlank() || (!force && query == activeSearchQuery)) return

        cancelSearch()
        val linkTrackId = DeepLinkHandler.extractTrackId(query)
        if (linkTrackId != null) {
            onPlayExternalTrackId(linkTrackId)
            return
        }

        val targetSource = resolveAllowedSource(searchSource)
        if (targetSource != searchSource) {
            searchSource = targetSource
        }
        searchResult = null
        onError(null)
        activeSearchQuery = query
        searchJob = launchSafe {
            try {
                when (targetSource) {
                    SearchSource.LOCAL -> {
                        val localResults = withContext(DispatcherIO) {
                            findMatchingLocalTracks(query).map { TypedResult("track", track = it.toTrackInfo()) }
                        }
                        searchResult = SearchResults(query = query, items = localResults)
                    }
                    SearchSource.SOUNDCLOUD -> {
                        val scTracks = withContext(DispatcherIO) {
                            repository.searchSoundCloudTracks(query)
                        }
                        searchResult = SearchResults(
                            query = query,
                            items = scTracks.map { TypedResult("track", track = it) },
                        )
                    }
                    SearchSource.YOUTUBE -> {
                        searchResult = withContext(DispatcherIO) {
                            repository.searchYouTubeCatalog(query)
                        }
                    }
                    SearchSource.YANDEX -> {
                        if (getAccessToken().isBlank()) {
                            searchResult = SearchResults(query = query, items = emptyList())
                            onError("Войдите в Яндекс Музыку для онлайн-поиска или выберите «На диске».")
                            return@launchSafe
                        }
                        val onlineResult = withContext(DispatcherIO) {
                            try {
                                repository.searchInstant(query)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        }
                        if (onlineResult != null) {
                            searchResult = SearchResults(
                                query = query,
                                items = onlineResult.items,
                            )
                        } else {
                            searchResult = SearchResults(query = query, items = emptyList())
                            onError("Поиск в Яндекс Музыке недоступен.")
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = when (targetSource) {
                    SearchSource.SOUNDCLOUD ->
                        "SoundCloud недоступен: ${e.message ?: "ошибка сети"}. Проверьте настройки в «Внешние источники»."
                    SearchSource.YOUTUBE ->
                        "YouTube Music недоступен: ${e.message ?: "ошибка сети"}. Проверьте настройки в «Внешние источники»."
                    SearchSource.LOCAL -> e.message ?: "Ошибка поиска на диске"
                    SearchSource.YANDEX -> e.message ?: e.toString()
                }
                if (searchResult == null) {
                    searchResult = SearchResults(query = query, items = emptyList())
                }
                onError(msg)
                AppLogger.e("SearchCoordinator", "Ошибка поиска ($targetSource): ${e.message}")
            } finally {
                if (isActive) activeSearchQuery = null
            }
        }
    }

    fun cancelSearch() {
        activeSearchQuery = null
        searchJob?.cancel()
        searchJob = null
    }

    fun clearSearch() {
        cancelSearch()
        searchQuery = ""
        searchResult = null
        onError(null)
        onSearchCleared()
    }

    private fun findMatchingLocalTracks(query: String): List<FullTrackInfo> {
        val text = query.trim()
        if (text.isBlank()) return emptyList()
        val queryWords = text.lowercase().split(" ", "-", "_").filter { it.isNotBlank() }
        return getCachedLocalTracks().filter { t ->
            val title = t.title.lowercase()
            val artists = t.artists.joinToString(" ") { it.name }.lowercase()
            val albums = t.albums.joinToString(" ") { it.title }.lowercase()
            val fileName = (t.realId?.substringAfterLast('/') ?: "").lowercase()

            title.contains(text, ignoreCase = true) ||
                artists.contains(text, ignoreCase = true) ||
                albums.contains(text, ignoreCase = true) ||
                fileName.contains(text, ignoreCase = true) ||
                (queryWords.size > 1 && queryWords.all { w ->
                    title.contains(w) || artists.contains(w) || fileName.contains(w) || albums.contains(w)
                })
        }
    }
}
