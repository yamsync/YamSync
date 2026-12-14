package io.github.audiz.releases

import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.NewReleaseAlbum
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.random.Random

internal object HomeFreshTracksSelector {

    fun pickNoveltiesEditorialPlaylist(
        editorialPlaylists: List<PlaylistInfo>,
        random: Random = Random.Default,
    ): PlaylistInfo? {
        if (editorialPlaylists.isEmpty()) return null
        val novelties = editorialPlaylists.filter { pl ->
            pl.title.contains("новинк", ignoreCase = true)
        }
        if (novelties.isNotEmpty()) {
            return novelties[random.nextInt(novelties.size)]
        }
        val premieres = editorialPlaylists.filter { pl ->
            pl.title.contains("премьер", ignoreCase = true)
        }
        if (premieres.isNotEmpty()) {
            return premieres[random.nextInt(premieres.size)]
        }
        return null
    }

    fun selectFreshTrio(
        yandexPool: List<FullTrackInfo>,
        youtubePool: List<FullTrackInfo>,
        isExcluded: (FullTrackInfo) -> Boolean = { false },
        avoidTrackIds: Set<String> = emptySet(),
        limit: Int = 3,
        random: Random = Random.Default,
    ): List<FullTrackInfo> {
        val seenKeys = HashSet<String>()

        fun tasteKey(track: FullTrackInfo): String {
            val artist = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
            val title = normalizeTrackTastePart(track.title)
            return if (artist.isNotEmpty() && title.isNotEmpty()) "$artist|$title" else track.id
        }

        fun cleanPool(raw: List<FullTrackInfo>): List<FullTrackInfo> {
            val fresh = ArrayList<FullTrackInfo>()
            val fallback = ArrayList<FullTrackInfo>()
            val localSeen = HashSet<String>()
            for (t in raw) {
                if (t.title.isBlank() || isExcluded(t)) continue
                val key = tasteKey(t)
                if (!localSeen.add(key)) continue
                if (t.id in avoidTrackIds) fallback.add(t) else fresh.add(t)
            }
            return fresh.shuffled(random) + fallback.shuffled(random)
        }

        val ytClean = cleanPool(youtubePool)
        val yaClean = cleanPool(yandexPool)

        val picked = ArrayList<FullTrackInfo>(limit)
        fun takeFrom(pool: List<FullTrackInfo>, count: Int) {
            var added = 0
            for (track in pool) {
                if (added >= count || picked.size >= limit) break
                val key = tasteKey(track)
                if (seenKeys.add(key)) {
                    picked.add(track)
                    added++
                }
            }
        }

        if (ytClean.isNotEmpty() && yaClean.isNotEmpty()) {
            takeFrom(ytClean, 2)
            takeFrom(yaClean, 1)
            if (picked.size < limit) takeFrom(ytClean, limit - picked.size)
            if (picked.size < limit) takeFrom(yaClean, limit - picked.size)
        } else if (ytClean.isNotEmpty()) {
            takeFrom(ytClean, limit)
        } else {
            takeFrom(yaClean, limit)
        }

        return picked.shuffled(random)
    }
}

internal class HomeFreshTracksCoordinator(
    private val repository: MusicRepository,
    private val availability: YouTubeAvailabilityMonitor,
    private val fetchEditorialTracks: suspend (uuid: String?, uid: Long, kind: Long, limit: Int) -> List<FullTrackInfo>,
    private val isTrackExcluded: (FullTrackInfo) -> Boolean,
) {
    private val mutex = Mutex()
    private var cachedYandexPool: List<FullTrackInfo> = emptyList()
    private var cachedYandexPlaylistKey: String? = null
    private var cachedYoutubePool: List<FullTrackInfo> = emptyList()
    private var cachedYoutubeSignature: String? = null

    val hasEnoughForReshuffle: Boolean
        get() = (cachedYandexPool.size + cachedYoutubePool.size) > 3

    suspend fun loadTrio(
        editorialPlaylists: List<PlaylistInfo>,
        youtubeReleases: List<NewReleaseAlbum>,
        avoidTrackIds: Set<String> = emptySet(),
    ): List<FullTrackInfo> = mutex.withLock {
        val noveltiesPlaylist = HomeFreshTracksSelector.pickNoveltiesEditorialPlaylist(editorialPlaylists)
        val yaKey = noveltiesPlaylist?.let { "${it.playlistUuid}|${it.uid}|${it.kind}" }
        val needYandexFetch = noveltiesPlaylist != null && (cachedYandexPool.isEmpty() || cachedYandexPlaylistKey != yaKey)

        val ytSignature = youtubeReleases.take(6).joinToString(",") { it.externalBrowseId ?: it.id.toString() }
        val ytReachable = youtubeReleases.isNotEmpty() && availability.checkAvailability()
        val needYoutubeFetch = ytReachable && (cachedYoutubePool.isEmpty() || cachedYoutubeSignature != ytSignature)

        if (!ytReachable) {
            cachedYoutubePool = emptyList()
            cachedYoutubeSignature = null
        }

        if (needYandexFetch || needYoutubeFetch) {
            withContext(DispatcherIO) {
                coroutineScope {
                    val yaDeferred = if (needYandexFetch && noveltiesPlaylist != null) {
                        async {
                            try {
                                fetchEditorialTracks(
                                    noveltiesPlaylist.playlistUuid?.takeIf { it.isNotBlank() },
                                    noveltiesPlaylist.uid,
                                    noveltiesPlaylist.kind ?: 0L,
                                    EDITORIAL_POOL_LIMIT,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                AppLogger.w(TAG, "Не удалось загрузить плейлист новинок Яндекса: ${e.message}")
                                emptyList()
                            }
                        }
                    } else null

                    val ytDeferred = if (needYoutubeFetch) {
                        async {
                            fetchYouTubeFreshTracks(youtubeReleases)
                        }
                    } else null

                    yaDeferred?.await()?.let { tracks ->
                        if (tracks.isNotEmpty()) {
                            cachedYandexPool = tracks
                            cachedYandexPlaylistKey = yaKey
                        }
                    }
                    ytDeferred?.await()?.let { tracks ->
                        cachedYoutubePool = tracks
                        cachedYoutubeSignature = ytSignature
                    }
                }
            }
        }

        HomeFreshTracksSelector.selectFreshTrio(
            yandexPool = cachedYandexPool,
            youtubePool = cachedYoutubePool,
            isExcluded = isTrackExcluded,
            avoidTrackIds = avoidTrackIds,
        )
    }

    fun reshuffle(currentTrackIds: Set<String>): List<FullTrackInfo> {
        return HomeFreshTracksSelector.selectFreshTrio(
            yandexPool = cachedYandexPool,
            youtubePool = cachedYoutubePool,
            isExcluded = isTrackExcluded,
            avoidTrackIds = currentTrackIds,
        )
    }

    fun clearYouTubePool() {
        cachedYoutubePool = emptyList()
        cachedYoutubeSignature = null
    }

    private suspend fun fetchYouTubeFreshTracks(releases: List<NewReleaseAlbum>): List<FullTrackInfo> {
        val candidates = releases
            .filter { !it.externalBrowseId.isNullOrBlank() }
            .sortedByDescending { (it.year ?: 0) * 2 + if (it.type == "single") 1 else 0 }
            .take(10)
            .shuffled()
            .take(MAX_YT_RELEASES_TO_OPEN)

        if (candidates.isEmpty()) return emptyList()

        return coroutineScope {
            candidates.map { release ->
                async {
                    val browseId = release.externalBrowseId ?: return@async emptyList()
                    try {
                        val (_, tracks) = repository.getPlaylistWithTracksByUuid(browseId)
                        tracks.shuffled().take(2)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLogger.w(TAG, "Не удалось загрузить треки релиза YouTube ${release.title}: ${e.message}")
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
    }

    companion object {
        private const val TAG = "HomeFreshTracks"
        private const val EDITORIAL_POOL_LIMIT = 40
        private const val MAX_YT_RELEASES_TO_OPEN = 3
    }
}
