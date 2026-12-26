package io.github.audiz.tracklist

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.external.isYouTubeArtistId
import io.github.audiz.models.ArtistAlbumInfo
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ArtistAlbumFilter(val label: String) {
    ALL("Все"),
    ALBUMS("Альбомы"),
    SINGLES("Синглы и EP"),
}

enum class ArtistAlbumSort(val label: String, val apiParam: String) {
    YEAR("Сначала новые", "year"),
    RATING("По популярности", "rating"),
}

private data class CachedArtistAlbums(
    val albums: List<ArtistAlbumInfo>,
    val total: Int,
    val nextPage: Int,
    val canLoadMore: Boolean,
)

class ArtistAlbumsCoordinator(
    scope: CoroutineScope,
    private val repository: MusicRepository,
) {
    private val coordinatorScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val cache = mutableMapOf<Pair<String, ArtistAlbumSort>, CachedArtistAlbums>()
    private val pageSize = 50
    private var loadJob: Job? = null
    private var nextPage = 0

    var isVisible by mutableStateOf(false)
        private set

    var artistId by mutableStateOf<String?>(null)
        private set

    var artistName by mutableStateOf("")
        private set

    val albums = mutableStateListOf<ArtistAlbumInfo>()

    var totalCount by mutableIntStateOf(0)
        private set

    var isLoading by mutableStateOf(false)
        private set

    var isLoadingMore by mutableStateOf(false)
        private set

    var canLoadMore by mutableStateOf(false)
        private set

    var errorMessage by mutableStateOf<String?>(null)
        private set

    var selectedFilter by mutableStateOf(ArtistAlbumFilter.ALL)
        private set

    var sortBy by mutableStateOf(ArtistAlbumSort.YEAR)
        private set

    val canChangeSort: Boolean
        get() = artistId?.let { !isYouTubeArtistId(it) } == true

    val filteredAlbums: List<ArtistAlbumInfo>
        get() = when (selectedFilter) {
            ArtistAlbumFilter.ALL -> albums
            ArtistAlbumFilter.ALBUMS -> albums.filterNot { it.isSingleOrEp }
            ArtistAlbumFilter.SINGLES -> albums.filter { it.isSingleOrEp }
        }

    fun open(artistId: String, artistName: String) {
        val normalizedId = artistId.trim()
        if (normalizedId.isBlank()) return
        val isSameArtist = this.artistId == normalizedId
        this.artistId = normalizedId
        this.artistName = artistName.trim().ifBlank { this.artistName }
        this.isVisible = true
        if (!isSameArtist) {
            selectedFilter = ArtistAlbumFilter.ALL
            sortBy = ArtistAlbumSort.YEAR
        }
        val cached = cache[normalizedId to sortBy]
        if (cached != null) {
            applyCached(cached)
        } else {
            loadInitial(forceRefresh = false)
        }
    }

    fun close() {
        loadJob?.cancel()
        isVisible = false
        isLoading = false
        isLoadingMore = false
    }

    fun selectFilter(filter: ArtistAlbumFilter) {
        selectedFilter = filter
    }

    fun selectSort(sort: ArtistAlbumSort) {
        if (!canChangeSort || sortBy == sort) return
        sortBy = sort
        val id = artistId ?: return
        val cached = cache[id to sort]
        if (cached != null) {
            applyCached(cached)
        } else {
            loadInitial(forceRefresh = false)
        }
    }

    fun refresh() {
        loadInitial(forceRefresh = true)
    }

    fun loadNextPage() {
        val id = artistId ?: return
        if (!canLoadMore || isLoading || isLoadingMore) return
        val activeSort = sortBy
        val requestedPage = nextPage
        isLoadingMore = true
        loadJob = coordinatorScope.launch(Dispatchers.Main.immediate) {
            try {
                val pageResult = withContext(DispatcherIO) {
                    repository.getArtistAlbums(
                        artistId = id,
                        page = requestedPage,
                        pageSize = pageSize,
                        sortBy = activeSort.apiParam,
                    )
                }
                if (artistId != id || sortBy != activeSort) return@launch
                val existingKeys = albums.mapTo(HashSet()) { it.stableKey }
                val uniqueNew = pageResult.albums.filter { it.stableKey !in existingKeys }
                albums.addAll(uniqueNew)
                nextPage = requestedPage + 1
                totalCount = pageResult.total.coerceAtLeast(albums.size)
                canLoadMore = pageResult.hasMore && uniqueNew.isNotEmpty()
                cache[id to activeSort] = CachedArtistAlbums(
                    albums = albums.toList(),
                    total = totalCount,
                    nextPage = nextPage,
                    canLoadMore = canLoadMore,
                )
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLogger.e("ArtistAlbumsCoordinator", "Ошибка догрузки альбомов артиста $id: ${e.message}", e)
            } finally {
                isLoadingMore = false
            }
        }
    }

    fun dispose() {
        coordinatorScope.cancel()
    }

    private fun applyCached(cached: CachedArtistAlbums) {
        loadJob?.cancel()
        albums.clear()
        albums.addAll(cached.albums)
        totalCount = cached.total
        nextPage = cached.nextPage
        canLoadMore = cached.canLoadMore
        isLoading = false
        isLoadingMore = false
        errorMessage = null
    }

    private fun loadInitial(forceRefresh: Boolean) {
        val id = artistId ?: return
        val activeSort = sortBy
        if (forceRefresh) {
            cache.remove(id to activeSort)
        }
        loadJob?.cancel()
        if (!forceRefresh) {
            albums.clear()
            totalCount = 0
        }
        nextPage = 0
        canLoadMore = false
        errorMessage = null
        isLoading = true
        isLoadingMore = false

        loadJob = coordinatorScope.launch(Dispatchers.Main.immediate) {
            try {
                val pageResult = withContext(DispatcherIO) {
                    repository.getArtistAlbums(
                        artistId = id,
                        page = 0,
                        pageSize = pageSize,
                        sortBy = activeSort.apiParam,
                    )
                }
                if (artistId != id || sortBy != activeSort) return@launch
                albums.clear()
                albums.addAll(pageResult.albums)
                nextPage = 1
                totalCount = pageResult.total.coerceAtLeast(albums.size)
                canLoadMore = pageResult.hasMore
                errorMessage = null
                cache[id to activeSort] = CachedArtistAlbums(
                    albums = albums.toList(),
                    total = totalCount,
                    nextPage = nextPage,
                    canLoadMore = canLoadMore,
                )
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLogger.e("ArtistAlbumsCoordinator", "Ошибка загрузки альбомов артиста $id: ${e.message}", e)
                if (albums.isEmpty()) {
                    errorMessage = e.message ?: "Не удалось загрузить альбомы"
                }
            } finally {
                isLoading = false
            }
        }
    }
}
