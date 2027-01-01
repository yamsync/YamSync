package io.github.audiz.releases

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.likes.HiddenRecommendationsStore
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.NewReleaseAlbum
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.ArtistSimilarityStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class HomeFeedCoordinator(
    private val scope: CoroutineScope,
    private val launchSafe: (suspend CoroutineScope.() -> Unit) -> Job,
    private val repository: MusicRepository,
    private val availability: YouTubeAvailabilityMonitor,
    private val recentPlaybackHistory: RecentPlaybackHistory,
    private val artistSimilarityStore: ArtistSimilarityStore,
    private val getLikedTracksStore: () -> LikedTracksStore,
    private val getHiddenRecommendationsStore: () -> HiddenRecommendationsStore,
    private val getMusicStoragePath: () -> String,
    private val getAccessToken: () -> String,
    private val isYouTubeEnabled: () -> Boolean,
    private val getEditorialNewReleases: () -> List<NewReleaseAlbum>,
    private val getEditorialPlaylists: () -> List<PlaylistInfo>,
    private val fetchEditorialTracks: suspend (String?, Long, Long, Int) -> List<FullTrackInfo>,
    private val isTrackExcluded: (FullTrackInfo) -> Boolean,
    private val isArtistHidden: (String) -> Boolean = { artist -> getHiddenRecommendationsStore().isArtistHidden(artist) },
    private val awaitCollectionStoreLoaded: suspend () -> Unit = {},
    private val getCollectionSignals: () -> UserCollectionTasteBundle = { UserCollectionTasteBundle.EMPTY },
) {
    private val youTubeNewReleasesCoordinator by lazy {
        YouTubeNewReleasesCoordinator(
            repository = repository,
            availability = availability,
            likedTracksStore = getLikedTracksStore(),
            recentPlaybackHistory = recentPlaybackHistory,
            artistSimilarityStore = artistSimilarityStore,
            isArtistHidden = isArtistHidden,
            getMusicStoragePath = getMusicStoragePath,
            awaitCollectionStoreLoaded = awaitCollectionStoreLoaded,
            getCollectionSignals = getCollectionSignals,
        )
    }

    private val homeFreshTracksCoordinator by lazy {
        HomeFreshTracksCoordinator(
            repository = repository,
            availability = availability,
            fetchEditorialTracks = fetchEditorialTracks,
            isTrackExcluded = isTrackExcluded,
        )
    }

    private val youtubeNewReleases = mutableStateListOf<NewReleaseAlbum>()
    private var youtubeReleasesJob: Job? = null

    val homeFreshTracks = mutableStateListOf<FullTrackInfo>()
    var canReshuffleHomeFreshTracks by mutableStateOf(false)
        private set
    private var homeFreshTracksJob: Job? = null

    var latestHistoryCoverUri by mutableStateOf<String?>(null)

    val combinedNewReleases: List<NewReleaseAlbum> by derivedStateOf {
        mergeNewReleases(
            yandexReleases = getEditorialNewReleases(),
            youtubeReleases = youtubeNewReleases.toList(),
        )
    }

    fun clearYouTubePool() {
        homeFreshTracksCoordinator.clearYouTubePool()
    }

    fun onYouTubeDisabled() {
        youtubeReleasesJob?.cancel()
        youtubeNewReleases.clear()
        clearDisallowedHistoryCoverIfNeeded()
        refreshHomeFreshTracks()
    }

    fun clearDisallowedHistoryCoverIfNeeded() {
        if (latestHistoryCoverUri?.let { !repository.isImageUrlAllowed(it) } == true) {
            latestHistoryCoverUri = null
            refreshLatestHistoryCover()
        }
    }

    fun refreshYouTubeNewReleasesIfEmpty() {
        if (youtubeNewReleases.isEmpty() && isYouTubeEnabled()) {
            refreshYouTubeNewReleases(force = true)
        }
    }

    fun refreshYouTubeNewReleases(force: Boolean = false) {
        youtubeReleasesJob?.cancel()
        if (!isYouTubeEnabled()) {
            youtubeNewReleases.clear()
            refreshHomeFreshTracks()
            return
        }
        youtubeReleasesJob = scope.launch {
            val loaded = try {
                youTubeNewReleasesCoordinator.loadPersonalizedReleases(force = force)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось загрузить релизы YouTube: ${e.message}")
                emptyList()
            }
            youtubeNewReleases.clear()
            youtubeNewReleases.addAll(loaded)
            refreshHomeFreshTracks()
        }
    }

    fun refreshHomeFreshTracks() {
        homeFreshTracksJob?.cancel()
        homeFreshTracksJob = scope.launch {
            val trio = try {
                homeFreshTracksCoordinator.loadTrio(
                    editorialPlaylists = getEditorialPlaylists(),
                    youtubeReleases = youtubeNewReleases.toList(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось обновить свежие треки: ${e.message}")
                emptyList()
            }
            if (trio.isNotEmpty()) {
                homeFreshTracks.clear()
                homeFreshTracks.addAll(trio)
            }
            canReshuffleHomeFreshTracks = homeFreshTracksCoordinator.hasEnoughForReshuffle
        }
    }

    fun reshuffleHomeFreshTracks() {
        val currentIds = homeFreshTracks.mapTo(HashSet()) { it.id }
        val next = homeFreshTracksCoordinator.reshuffle(currentIds)
        if (next.isNotEmpty()) {
            homeFreshTracks.clear()
            homeFreshTracks.addAll(next)
        }
        canReshuffleHomeFreshTracks = homeFreshTracksCoordinator.hasEnoughForReshuffle
    }

    fun refreshLatestHistoryCover() {
        launchSafe {
            recentPlaybackHistory.awaitLoaded()
            val localCover = recentPlaybackHistory.latestCoverUri(
                onlyMeaningfulListens = true,
                isCoverAllowed = repository::isImageUrlAllowed,
            )
            if (!localCover.isNullOrBlank()) {
                latestHistoryCoverUri = localCover
            }
            if (getAccessToken().isBlank()) return@launchSafe
            val cover = withContext(DispatcherIO) {
                try {
                    repository.getLatestHistoryCoverUri()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            if (!cover.isNullOrBlank() && latestHistoryCoverUri.isNullOrBlank()) {
                latestHistoryCoverUri = cover
            }
        }
    }

    private companion object {
        const val TAG = "HomeFeedCoordinator"
    }
}
