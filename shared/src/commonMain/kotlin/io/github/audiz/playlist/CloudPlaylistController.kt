package io.github.audiz.playlist

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.loadEditorialShowcaseCache
import io.github.audiz.loadPersonalPlaylistsCache
import io.github.audiz.loadUserPlaylistsCache
import io.github.audiz.models.ChartCollection
import io.github.audiz.models.EditorialShowcaseData
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.NewReleaseAlbum
import io.github.audiz.models.PersonalPlaylistItemData
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.YandexPlaylistDetails
import io.github.audiz.saveEditorialShowcaseCache
import io.github.audiz.savePersonalPlaylistsCache
import io.github.audiz.saveUserPlaylistsCache
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class CloudPlaylistController(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    private val getMusicStoragePath: () -> String,
    private val getAccessToken: () -> String,
    private val launchSafe: (suspend CoroutineScope.() -> Unit) -> Job,
    private val notifyPlaylistsChanged: () -> Unit,
    private val onStatusMessage: (String) -> Unit,
) {
    val personalPlaylists = mutableStateListOf<PersonalPlaylistItemData>()
    var isPersonalPlaylistsLoading by mutableStateOf(false)
        private set

    val editorialCharts = mutableStateListOf<ChartCollection>()
    val editorialPlaylists = mutableStateListOf<PlaylistInfo>()
    val editorialNewReleases = mutableStateListOf<NewReleaseAlbum>()
    var isEditorialShowcaseLoading by mutableStateOf(false)
        private set
    private var editorialShowcaseJob: Job? = null

    val userPlaylists = mutableStateListOf<PlaylistInfo>()
    var isUserPlaylistsLoading by mutableStateOf(false)
        private set
    var currentOpenUserPlaylist by mutableStateOf<PlaylistInfo?>(null)

    val userPlaylistsTrackIds = mutableStateMapOf<Long, Set<String>>()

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
                            AppLogger.d(TAG, "Загружено персональных плейлистов: ${playlists.size}")
                            withContext(DispatcherIO) {
                                savePersonalPlaylistsCache(storagePath, playlists)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLogger.e(TAG, "Ошибка загрузки персональных плейлистов: ${e.message}", e)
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
                            AppLogger.d(TAG, "Загружено персональных плейлистов из кеша: ${cached.size}")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLogger.e(TAG, "Ошибка загрузки персональных плейлистов из кеша: ${e.message}", e)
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
                        AppLogger.d(TAG, "Загружена витрина (чартов: ${showcase.charts.size}, плейлистов: ${showcase.newPlaylists.size}, релизов: ${showcase.newReleases.size})")
                        withContext(DispatcherIO) {
                            saveEditorialShowcaseCache(storagePath, showcase)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.e(TAG, "Ошибка загрузки витрины: ${e.message}", e)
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
                        AppLogger.d(TAG, "Загружено пользовательских плейлистов из Яндекса: ${playlists.size}")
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
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    AppLogger.e(TAG, "Ошибка загрузки пользовательских плейлистов: ${e.message}", e)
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
                        AppLogger.d(TAG, "Загружено пользовательских плейлистов из кеша: ${cached.size}")
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    AppLogger.e(TAG, "Ошибка загрузки пользовательских плейлистов из кеша: ${e.message}", e)
                }
            }
            isUserPlaylistsLoading = false
        }
    }

    fun yandexPlaylistsContaining(trackId: String): List<PlaylistInfo> {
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
                    revision = if ((updated.revision ?: 0) > 0) updated.revision else playlist.revision,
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

            val (resolvedTrackId, albumId) = resolveYandexTrackIdAndAlbum(track, "добавлении")
            if (resolvedTrackId.toLongOrNull() == null) {
                onStatusMessage("❌ Трек не найден в каталоге Яндекс Музыки")
                onComplete?.invoke(false)
                return@launchSafe
            }

            val success = repository.addTrackToPlaylist(kind, resolvedTrackId, albumId)
            if (success) {
                onStatusMessage("✅ Добавлено в плейлист Яндекс: ${track.title}")
                val rawTrackId = track.id.removePrefix("local:").substringBefore(":")
                val currentIds = userPlaylistsTrackIds[kind] ?: emptySet()
                userPlaylistsTrackIds[kind] = currentIds + resolvedTrackId + rawTrackId
                notifyPlaylistsChanged()
                updateCachedPlaylistTrackCount(kind, delta = +1)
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
        onComplete: ((Boolean) -> Unit)? = null,
    ): Job? {
        val kind = playlist.kind
        if (kind == null || kind <= 0L) {
            onStatusMessage("❌ Некорректный идентификатор плейлиста")
            onComplete?.invoke(false)
            return null
        }

        return launchSafe {
            onStatusMessage("⏳ Удаление из плейлиста '${playlist.title}': ${track.title}...")
            val (cleanTrackId, _) = resolveYandexTrackIdAndAlbum(track, "удалении")

            val success = withContext(DispatcherIO) { repository.removeTrackFromPlaylist(kind, cleanTrackId) }
            if (success) {
                onStatusMessage("✅ Удалено из плейлиста '${playlist.title}': ${track.title}")
                val rawTrackId = track.id.removePrefix("local:").substringBefore(":")
                val currentIds = userPlaylistsTrackIds[kind] ?: emptySet()
                userPlaylistsTrackIds[kind] = currentIds - cleanTrackId - rawTrackId
                notifyPlaylistsChanged()
                updateCachedPlaylistTrackCount(kind, delta = -1)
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

    private suspend fun resolveYandexTrackIdAndAlbum(track: FullTrackInfo, contextLabel: String): Pair<String, Long?> {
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
                AppLogger.e(TAG, "Ошибка сопоставления локального трека при $contextLabel: ${e.message}", e)
            }
        }
        return cleanTrackId to albumId
    }

    private suspend fun updateCachedPlaylistTrackCount(kind: Long, delta: Int) {
        val idx = userPlaylists.indexOfFirst { it.kind == kind }
        if (idx < 0) return
        val cur = userPlaylists[idx]
        val newCount = (cur.trackCount + delta).coerceAtLeast(0)
        userPlaylists[idx] = cur.copy(trackCount = newCount)
        val storagePath = getMusicStoragePath()
        withContext(DispatcherIO) {
            saveUserPlaylistsCache(storagePath, userPlaylists.toList())
        }
    }

    private companion object {
        const val TAG = "PlaylistManager"
    }
}
