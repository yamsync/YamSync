package io.github.audiz.auto

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import io.github.audiz.MediaPlaybackBridge
import io.github.audiz.SearchViewModel
import io.github.audiz.models.LastPlaybackType
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.OurWaveSeeds
import io.github.audiz.wave.WaveManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
internal class AutoPlaybackController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val ensureViewModel: () -> SearchViewModel?,
    private val libraryRepository: AutoMediaLibraryRepository,
    private val onStateHintChanged: () -> Unit,
) {
    companion object {
        private const val TAG = "AutoPlaybackController"
    }

    private var activeDispatchJob: Job? = null

    fun playMediaItem(item: MediaItem) {
        activeDispatchJob?.cancel()
        activeDispatchJob = scope.launch(Dispatchers.Main.immediate) {
            try {
                dispatchMediaItem(item)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLogger.e(TAG, "Ошибка запуска элемента ${item.mediaId}: ${t.message}", t)
            } finally {
                onStateHintChanged()
            }
        }
    }

    fun resumeOrStartPlayback() {
        activeDispatchJob?.cancel()
        activeDispatchJob = scope.launch(Dispatchers.Main.immediate) {
            try {
                val vm = ensureViewModel() ?: return@launch
                resumeOrStartInternal(vm)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLogger.e(TAG, "Ошибка возобновления воспроизведения: ${t.message}", t)
            } finally {
                onStateHintChanged()
            }
        }
    }

    suspend fun buildResumptionItems(): MediaItemsWithStartPosition {
        val vm = withContext(Dispatchers.Main.immediate) { ensureViewModel() }
        val recentItem = libraryRepository.getChildren(AutoMediaId.RECENT_ROOT_ID, 0, 1).firstOrNull()
            ?: run {
                val fallbackTitle = MediaPlaybackBridge.currentTitle.ifBlank { "Моя Волна" }
                val fallbackArtist = MediaPlaybackBridge.currentArtist.ifBlank { "YamSync" }
                MediaItem.Builder()
                    .setMediaId(AutoMediaId.ResumeLastSession.encode())
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(fallbackTitle)
                            .setArtist(fallbackArtist)
                            .setIsPlayable(true)
                            .setIsBrowsable(false)
                            .setArtworkUri(AutoArtworkRegistry.iconUri(context, AutoIcon.CONTINUE))
                            .build()
                    )
                    .build()
            }
        val posMs = withContext(Dispatchers.Main.immediate) {
            vm?.playerPositionMs?.takeIf { it > 0L } ?: MediaPlaybackBridge.currentPositionMs.coerceAtLeast(0L)
        }
        return MediaItemsWithStartPosition(
            listOf(recentItem),
            0,
            if (posMs > 0L) posMs else C.TIME_UNSET,
        )
    }

    private suspend fun dispatchMediaItem(item: MediaItem) {
        val vm = ensureViewModel() ?: return
        val voiceQuery = item.requestMetadata.searchQuery
        if (voiceQuery != null) {
            if (voiceQuery.isBlank()) {
                resumeOrStartInternal(vm)
            } else {
                playFromVoiceQuery(vm, voiceQuery)
            }
            return
        }

        val parsed = AutoMediaId.parse(item.mediaId)
        AppLogger.d(TAG, "dispatchMediaItem: mediaId=${item.mediaId}, parsed=$parsed")
        when (parsed) {
            null -> {
                if (item.mediaId.isNotBlank()) {
                    vm.playActiveQueueTrack(item.mediaId)
                } else {
                    resumeOrStartInternal(vm)
                }
            }
            AutoMediaId.ResumeLastSession -> resumeOrStartInternal(vm)
            AutoMediaId.WaveDefault -> startDefaultWave(vm)
            AutoMediaId.WaveOurPersonal ->
                vm.startThematicWave("Наша Волна", listOf(OurWaveSeeds.PERSONAL), autoPlay = true)
            AutoMediaId.WaveOurDiscover ->
                vm.startThematicWave("Открытия", listOf(OurWaveSeeds.DISCOVER), autoPlay = true)
            AutoMediaId.WaveOurOffline ->
                vm.startThematicWave("Офлайн-волна", listOf(OurWaveSeeds.OFFLINE), autoPlay = true)
            AutoMediaId.WaveOurLibrary ->
                vm.startThematicWave("Только моё", listOf(OurWaveSeeds.LIBRARY), autoPlay = true)
            AutoMediaId.WaveOurLibraryPlusOne ->
                vm.startThematicWave("Моё +1", listOf(OurWaveSeeds.LIBRARY_PLUS_ONE), autoPlay = true)
            is AutoMediaId.WaveTasteScene -> {
                val scene = vm.dailyTasteScenes.firstOrNull { it.id == parsed.sceneId }
                if (scene != null) {
                    vm.startTasteSceneWave(scene)
                } else {
                    val slot = parsed.sceneId.removePrefix("scene_").toIntOrNull()
                    if (slot != null) {
                        vm.startThematicWave(null, listOf(OurWaveSeeds.sceneSeed(slot)), autoPlay = true)
                    } else {
                        startDefaultWave(vm)
                    }
                }
            }
            is AutoMediaId.WaveCurrentTrack -> {
                val title = vm.currentWaveTrackCandidate?.title ?: "По текущему треку"
                vm.startThematicWave(title, listOf(OurWaveSeeds.trackSeed(parsed.trackId)), autoPlay = true)
            }
            is AutoMediaId.WaveSeeds ->
                vm.startThematicWave(parsed.title.ifBlank { null }, parsed.seeds, autoPlay = true)
            is AutoMediaId.PlayCollection ->
                playCollection(vm, parsed.containerId, startTrackId = null, shuffle = parsed.shuffle)
            is AutoMediaId.TrackInCollection ->
                playCollection(vm, parsed.containerId, startTrackId = parsed.trackId, shuffle = null)
            is AutoMediaId.QueueTrack ->
                vm.playActiveQueueTrack(parsed.trackId)
            is AutoMediaId.HomeFreshTrack -> {
                val track = vm.homeFreshTracks.firstOrNull { it.id == parsed.trackId || it.realId == parsed.trackId }
                if (track != null) {
                    vm.playHomeFreshTrack(track)
                } else {
                    vm.playTrackByExternalId(parsed.trackId)
                }
            }
            is AutoMediaId.SearchTrack -> {
                val track = libraryRepository.findSearchTrack(parsed.trackId)
                if (track != null) {
                    vm.playStandaloneTrack(track)
                } else {
                    vm.playTrackByExternalId(parsed.trackId)
                }
            }
            AutoMediaId.Likes,
            AutoMediaId.History,
            AutoMediaId.Downloaded,
            is AutoMediaId.PersonalPlaylist,
            is AutoMediaId.UserPlaylist,
            is AutoMediaId.EditorialPlaylist,
            is AutoMediaId.LocalPlaylistNode,
            is AutoMediaId.ChartNode,
            is AutoMediaId.NewReleaseAlbumNode,
            is AutoMediaId.ArtistNode,
            is AutoMediaId.CustomSourceNode,
            is AutoMediaId.FolderNode ->
                playCollection(vm, parsed.encode(), startTrackId = null, shuffle = false)
            else -> resumeOrStartInternal(vm)
        }
    }

    private suspend fun playCollection(
        vm: SearchViewModel,
        containerId: String,
        startTrackId: String?,
        shuffle: Boolean?,
    ) {
        val collection = libraryRepository.resolveCollection(containerId)
        if (collection == null || collection.tracks.isEmpty()) {
            AppLogger.w(TAG, "Коллекция пуста или недоступна: $containerId")
            return
        }
        vm.playPreparedTrackList(
            tracks = collection.tracks,
            allTrackIds = collection.allTrackIds,
            startTrackId = startTrackId,
            title = collection.title,
            cacheKey = collection.cacheKey,
            isDownloaded = collection.isDownloaded,
            userPlaylist = collection.userPlaylist,
            queueSource = collection.queueSource,
            queueFolderPath = collection.queueFolderPath,
            session = collection.session,
            shuffle = shuffle,
        )
    }

    private suspend fun playFromVoiceQuery(vm: SearchViewModel, rawQuery: String) {
        val query = rawQuery.trim()
        AppLogger.d(TAG, "Голосовой запрос Android Auto: '$query'")
        val categories = vm.waveCategories.toList().ifEmpty { WaveManager.LOCAL_FALLBACK_CATEGORIES }
        when (val builtIn = AutoVoiceIntentMatcher.matchBuiltIn(query, categories)) {
            AutoVoiceTarget.DefaultWave -> {
                startDefaultWave(vm)
                return
            }
            AutoVoiceTarget.OurPersonalWave -> {
                vm.startThematicWave("Наша Волна", listOf(OurWaveSeeds.PERSONAL), autoPlay = true)
                return
            }
            AutoVoiceTarget.OurDiscoverWave -> {
                vm.startThematicWave("Открытия", listOf(OurWaveSeeds.DISCOVER), autoPlay = true)
                return
            }
            AutoVoiceTarget.OurOfflineWave -> {
                vm.startThematicWave("Офлайн-волна", listOf(OurWaveSeeds.OFFLINE), autoPlay = true)
                return
            }
            AutoVoiceTarget.OurLibraryWave -> {
                vm.startThematicWave("Только моё", listOf(OurWaveSeeds.LIBRARY), autoPlay = true)
                return
            }
            AutoVoiceTarget.Likes -> {
                playCollection(vm, AutoMediaId.Likes.encode(), startTrackId = null, shuffle = false)
                return
            }
            AutoVoiceTarget.History -> {
                playCollection(vm, AutoMediaId.History.encode(), startTrackId = null, shuffle = false)
                return
            }
            AutoVoiceTarget.Downloaded -> {
                playCollection(vm, AutoMediaId.Downloaded.encode(), startTrackId = null, shuffle = false)
                return
            }
            is AutoVoiceTarget.WaveOption -> {
                vm.startThematicWave(builtIn.option.title, builtIn.option.seeds, autoPlay = true)
                return
            }
            null -> Unit
        }

        val results = libraryRepository.getSearchResult(query, 0, 20)
        val playable = results.firstOrNull { it.mediaMetadata.isPlayable == true }
        if (playable != null) {
            dispatchMediaItem(playable)
            return
        }
        val firstBrowsable = results.firstOrNull()
        if (firstBrowsable != null) {
            dispatchMediaItem(firstBrowsable)
            return
        }
        resumeOrStartInternal(vm)
    }

    private suspend fun resumeOrStartInternal(vm: SearchViewModel) {
        if (vm.playerIsPlaying && !vm.playerIsPaused) return
        if (vm.playerIsPaused || !vm.playerTrackId.isNullOrBlank()) {
            MediaPlaybackBridge.onPlay?.invoke()
            return
        }
        val session = vm.playbackSessionManager.currentSession ?: vm.playbackSessionManager.loadSession()
        if (session != null) {
            if (session.type == LastPlaybackType.WAVE) {
                vm.resumeLastSession(session)
                return
            }
            val collectionNode = when (session.type) {
                LastPlaybackType.DOWNLOADED -> AutoMediaId.Downloaded
                LastPlaybackType.YANDEX_LIKES -> AutoMediaId.Likes
                LastPlaybackType.YANDEX_HISTORY -> AutoMediaId.History
                LastPlaybackType.LOCAL_PLAYLIST -> session.id?.let { AutoMediaId.LocalPlaylistNode(it) }
                LastPlaybackType.YANDEX_USER_PLAYLIST -> AutoMediaId.UserPlaylist(
                    uid = session.uid ?: 0L,
                    kind = session.kind ?: 0L,
                    uuid = session.uuid.orEmpty(),
                )
                LastPlaybackType.YANDEX_UUID -> session.uuid?.let { AutoMediaId.EditorialPlaylist(0L, 0L, it) }
                LastPlaybackType.YANDEX_CHART -> session.chartId?.let { AutoMediaId.ChartNode(it) }
                LastPlaybackType.ALBUM -> session.albumId?.let { AutoMediaId.NewReleaseAlbumNode(it) }
                LastPlaybackType.ARTIST -> session.artistId?.let { AutoMediaId.ArtistNode(it) }
                LastPlaybackType.CUSTOM_SOURCE -> session.sourceId?.let { AutoMediaId.CustomSourceNode(it) }
                LastPlaybackType.CUSTOM_FOLDER -> session.path?.let {
                    AutoMediaId.FolderNode(session.sourceId.orEmpty(), it)
                }
                else -> null
            }
            if (collectionNode != null) {
                val resolved = libraryRepository.resolveCollection(collectionNode)
                if (resolved != null && resolved.tracks.isNotEmpty()) {
                    vm.playPreparedTrackList(
                        tracks = resolved.tracks,
                        allTrackIds = resolved.allTrackIds,
                        startTrackId = session.lastTrackId,
                        title = resolved.title,
                        cacheKey = resolved.cacheKey,
                        isDownloaded = resolved.isDownloaded,
                        userPlaylist = resolved.userPlaylist,
                        queueSource = resolved.queueSource,
                        queueFolderPath = resolved.queueFolderPath,
                        session = resolved.session,
                        shuffle = null,
                    )
                    return
                }
            }
        }
        startDefaultWave(vm)
    }

    private fun startDefaultWave(vm: SearchViewModel) {
        if (vm.currentAccessToken.isNotBlank()) {
            vm.resetToDefaultWave()
        } else {
            vm.startThematicWave("Наша Волна", listOf(OurWaveSeeds.PERSONAL), autoPlay = true)
        }
    }
}
