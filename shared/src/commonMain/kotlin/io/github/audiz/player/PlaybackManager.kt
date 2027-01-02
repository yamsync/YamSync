package io.github.audiz.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.AppConfigKeys
import io.github.audiz.AudioPlayer
import io.github.audiz.DispatcherIO
import io.github.audiz.SystemMediaControls
import io.github.audiz.TrackPlaySource
import io.github.audiz.acquirePlaybackWakeLock
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.dsp.AudioVisualizer
import io.github.audiz.external.isExternalTrackId
import io.github.audiz.external.isYouTubeMediaUrl
import io.github.audiz.external.isYouTubeTrackId
import io.github.audiz.external.resolveTrackCoverUri
import io.github.audiz.getFileSize
import io.github.audiz.getTracksFromLocalPaths
import io.github.audiz.likes.isUnavailableLikedTrackId
import io.github.audiz.loadAppConfig
import io.github.audiz.localFileExists
import io.github.audiz.models.DownloadedTrackAudio
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.TrackStreamMeta
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.releasePlaybackWakeLock
import io.github.audiz.saveAppConfig
import io.github.audiz.stream.LocalStreamProxy
import io.github.audiz.ui.CoverImageLoader
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

class PlaybackManager(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    val localTrackResolver: LocalTrackResolver,
    val queueSource: PlaybackQueueSource,
    val queueManager: PlaybackQueueManager = PlaybackQueueManager(),
    val waveBridge: WavePlaybackBridge? = null,
    private val getSelectedQuality: () -> String,
    private val isRecordToDisk: () -> Boolean,
    private val onTrackSavedToDisk: (() -> Unit)? = null,
    private val onTrackStarted: ((trackId: String, title: String, artist: String, coverUri: String?, isWave: Boolean, source: TrackPlaySource) -> Unit)? = null,
    private val onError: (String) -> Unit = {},
    private val onTrackMetadataChanged: ((FullTrackInfo) -> Unit)? = null,
    private val onPlaybackConfirmed: ((String) -> Unit)? = null,
    private val onPlaybackOutcome: ((trackId: String, listenedMs: Long, durationMs: Long, completed: Boolean) -> Unit)? = null,
    private val onPlaybackOutcomeDetails: ((PlaybackOutcomeDetails) -> Unit)? = null,
) {
    val audioPlayer = AudioPlayer()
    val systemMediaControls = SystemMediaControls()
    val upNextQueue = UpNextQueue()

    var isTrackLiked: ((String?) -> Boolean)? = null
    internal var trackLoudnessStore: TrackLoudnessStore? = null
    internal var checkYouTubeAvailable: (suspend () -> Boolean)? = null
    internal var onYouTubeAvailable: (() -> Unit)? = null
    internal var isYouTubeEnabled: () -> Boolean = { true }
    internal var isSoundCloudEnabled: () -> Boolean = { true }
    internal var resolveUnavailableExternalFallback: (suspend (FullTrackInfo) -> FullTrackInfo?)? = null
    internal var onTrackFallbackResolved: ((originalTrackId: String, resolvedTrack: FullTrackInfo) -> Unit)? = null
    internal var isRecordOnlyListened: () -> Boolean = { false }
    internal var shouldStopAtTrackEnd: (() -> Boolean)? = null
    internal var onTrackNaturallyCompletedForSleepTimer: (() -> Boolean)? = null
    internal var onPlaybackProgressTick: (() -> Unit)? = null
    internal var onPlaybackResumedOrStarted: (() -> Unit)? = null
    @Volatile private var sleepFadeMultiplier: Float = 1f

    var isPlaying by mutableStateOf(false)
        private set
    var isPaused by mutableStateOf(false)
        private set
    var trackId by mutableStateOf<String?>(null)
        private set
    var albumId by mutableStateOf<Long?>(null)
        private set
    var trackTitle by mutableStateOf("")
        private set
    var artistName by mutableStateOf("")
        private set
    var durationMs by mutableStateOf(0L)
        private set
    // Авторитетная длительность из метаданных/потока; защищает от 2x-удвоения AVFoundation на фрагментированных DASH M4A.
    private var authoritativeDurationMs: Long = 0L
    // Длительность предыдущего трека для отсечения устаревшего getDurationMs() на первых тиках перехода.
    private var previousTrackDurationMs: Long = 0L
    private var trackDurationGuardUntilMs: Long = 0L
    var positionMs by mutableStateOf(0L)
        private set
    var bitrate by mutableStateOf<Int?>(null)
        private set
    var isCurrentStreamOverridden by mutableStateOf(false)
        private set
    var isCurrentStreamRemoteFallback by mutableStateOf(false)
        private set
    private val resolvedRemoteFallbackByTrackId = mutableStateMapOf<String, Boolean>()

    fun resolvedRemoteFallbackForTrack(trackId: String): Boolean? = resolvedRemoteFallbackByTrackId[trackId]

    private fun recordResolvedRemoteFallback(targetTrackId: String, isRemoteFallback: Boolean) {
        if (!isYouTubeTrackId(targetTrackId)) return
        if (resolvedRemoteFallbackByTrackId.size >= 256 && targetTrackId !in resolvedRemoteFallbackByTrackId) {
            resolvedRemoteFallbackByTrackId.keys.firstOrNull()?.let { resolvedRemoteFallbackByTrackId.remove(it) }
        }
        resolvedRemoteFallbackByTrackId[targetTrackId] = isRemoteFallback
    }
    var coverUri by mutableStateOf<String?>(null)
        private set
    var volume by mutableStateOf(loadAppConfig(AppConfigKeys.PLAYER_VOLUME)?.toFloatOrNull() ?: 1f)
        private set
    var crossfadeSeconds by mutableStateOf(loadAppConfig(AppConfigKeys.PLAYER_CROSSFADE_SECONDS)?.toIntOrNull() ?: 3)

    val isShuffleEnabled: Boolean get() = queueManager.isShuffleEnabled
    val repeatMode: PlaybackRepeatMode get() = queueManager.repeatMode

    var isNextLoading by mutableStateOf(false)
        private set
    var isPrevLoading by mutableStateOf(false)
        private set
    var isPlayLoading by mutableStateOf(false)
        private set

    var currentPlayingFilePath: String? = null
        private set
    var currentPlayingSizeBytes: Long? = null
        private set
    var isCurrentTrackHQ: Boolean = false
        private set

    var standaloneTrack: FullTrackInfo? = null

    @Volatile private var appInForeground: Boolean = true
    private var restoringUpNext = false
    private var playTrackJob: Job? = null
    private var errorHandlingJob: Job? = null
    @Volatile private var playbackErrorSequence: Long = 0L
    @Volatile internal var isSeeking: Boolean = false
        private set
    @Volatile internal var hasTriggeredAutoAdvance: Boolean = false
    @Volatile private var lastSeekTimestamp: Long = 0L
    @Volatile private var lastPrevClickTimestamp: Long = 0L

    var wasInterruptedBySystem: Boolean = false
        private set

    private val listenTracker = PlaybackListenTracker()
    private val errorRecovery = PlaybackErrorRecovery()
    private val transitionLead = TransitionLeadEstimator { currentTimeMillis() }

    private val loudnessController = PlaybackLoudnessController(
        audioPlayer = audioPlayer,
        findTrackInfo = ::findTrackInfo,
        getCurrentTrackId = { trackId },
        getCurrentFilePath = { currentPlayingFilePath },
        getCurrentArtistName = { artistName },
        getCurrentTrackTitle = { trackTitle },
        getTrackLoudnessStore = { trackLoudnessStore },
    )

    private val progressMonitor = PlaybackProgressMonitor(
        scope = scope,
        manager = this,
        listenTracker = listenTracker,
        transitionLead = transitionLead,
        isRecordToDisk = isRecordToDisk,
        isRecordOnlyListened = { isRecordOnlyListened() },
    )

    private val queuePersistence = PlaybackQueuePersistence(scope)
    private val navigator = PlaybackNavigator(
        upNextQueue = upNextQueue,
        queueManager = queueManager,
        queueSource = queueSource,
        waveBridge = waveBridge,
        findTrackInfo = ::findTrackInfo,
        isTrackPlayable = { !isUnavailableLikedTrackId(it.id) },
    )
    private val audioWriter = DownloadedAudioWriter(repository, localTrackResolver, ::findTrackInfo)
    private val preloader = TrackPreloader(
        scope = scope,
        repository = repository,
        localTrackResolver = localTrackResolver,
        audioWriter = audioWriter,
        getSelectedQuality = getSelectedQuality,
        isRecordToDisk = { isRecordToDisk() && !isRecordOnlyListened() },
        onTrackSavedToDisk = onTrackSavedToDisk,
        currentTrackId = { trackId },
        plannedNextTrackId = { plannedNextTrack?.id },
        coverUriForTags = { coverUri },
    )

    internal val streamReadFailures get() = errorRecovery.streamReadFailures

    val isYouTubeVolumeNormalizationEnabled: Boolean
        get() = loudnessController.isYouTubeVolumeNormalizationEnabled
    val isYandexVolumeNormalizationEnabled: Boolean
        get() = loudnessController.isYandexVolumeNormalizationEnabled
    val youtubeLoudnessOffsetDb: Float
        get() = loudnessController.youtubeLoudnessOffsetDb
    val yandexLoudnessOffsetDb: Float
        get() = loudnessController.yandexLoudnessOffsetDb

    var plannedNextTrack: FullTrackInfo?
        get() = queueManager.plannedNextTrack
        set(value) { queueManager.plannedNextTrack = value }
    val preloadedAudio: PreloadedAudio? get() = preloader.preloadedAudio

    val playbackHistory: MutableList<String> get() = queueManager.playbackHistory
    val forwardHistory: MutableList<String> get() = queueManager.forwardHistory

    val isPlayingUpNextTrack: Boolean get() = navigator.isPlayingUpNextTrack

    constructor(
        scope: CoroutineScope,
        repository: MusicRepository,
        getMusicStoragePath: () -> String,
        getSelectedQuality: () -> String,
        isRecordToDisk: () -> Boolean,
        onTrackSavedToDisk: (() -> Unit)? = null,
        isTrackDownloaded: (artist: String, title: String) -> Boolean = { _, _ -> false },
        getLoadedTracks: () -> List<FullTrackInfo>,
        getSearchTracks: () -> List<FullTrackInfo> = { emptyList() },
        onLoadMoreTracks: (suspend () -> Boolean)? = null,
        isWaveMode: () -> Boolean = { false },
        onPlayWaveByIndex: ((Int, TrackPlaySource) -> Unit)? = null,
        onPlayNextWave: (() -> Unit)? = null,
        onPlayPrevWave: (() -> Unit)? = null,
        onWaveTrackFinished: ((crossfadeMs: Long) -> Unit)? = null,
        onInitialWave: ((autoPlay: Boolean, source: TrackPlaySource) -> Unit)? = null,
        getWaveTracks: () -> List<FullTrackInfo> = { emptyList() },
        getWaveCurrentIndex: () -> Int = { 0 },
        getNextWaveTrack: (() -> FullTrackInfo?)? = null,
        onWaveTrackFinishedReported: ((trackId: String?) -> Unit)? = null,
        onError: (String) -> Unit = {},
    ) : this(
        scope = scope,
        repository = repository,
        localTrackResolver = LocalTrackResolver(getMusicStoragePath),
        queueSource = object : PlaybackQueueSource {
            override fun getLoadedTracks(): List<FullTrackInfo> = getLoadedTracks()
            override fun getSearchTracks(): List<FullTrackInfo> = getSearchTracks()
            override suspend fun loadMoreTracks(): Boolean = onLoadMoreTracks?.invoke() ?: false
        },
        queueManager = PlaybackQueueManager(),
        waveBridge = object : WavePlaybackBridge {
            override val isWaveMode: Boolean get() = isWaveMode()
            override val waveTracks: List<FullTrackInfo> get() = getWaveTracks()
            override val waveCurrentIndex: Int get() = getWaveCurrentIndex()
            override fun playWaveTrack(index: Int, source: TrackPlaySource, crossfadeMs: Long) {
                onPlayWaveByIndex?.invoke(index, source)
            }
            override fun playNextWaveTrack(crossfadeMs: Long, source: TrackPlaySource) { onPlayNextWave?.invoke() }
            override fun playPrevWaveTrack() { onPlayPrevWave?.invoke() }
            override fun onWaveTrackFinished(crossfadeMs: Long) { onWaveTrackFinished?.invoke(crossfadeMs) }
            override fun loadInitialWave(autoPlay: Boolean, source: TrackPlaySource) { onInitialWave?.invoke(autoPlay, source) }
            override fun resumeOrLoadWave(autoPlay: Boolean, source: TrackPlaySource) {
                if (autoPlay && waveTracks.isNotEmpty()) playWaveTrack(waveCurrentIndex, source)
                else onInitialWave?.invoke(autoPlay, source)
            }
            override fun getNextWaveTrackCandidate(): FullTrackInfo? = getNextWaveTrack?.invoke()
            override fun reportWaveTrackFinished(trackId: String?) { onWaveTrackFinishedReported?.invoke(trackId) }
        },
        getSelectedQuality = getSelectedQuality,
        isRecordToDisk = isRecordToDisk,
        onTrackSavedToDisk = onTrackSavedToDisk,
        onError = onError,
    )

    companion object {
        const val PREV_RESTART_THRESHOLD_MS = 5000L
        const val PREV_DOUBLE_CLICK_WINDOW_MS = 2000L
        private const val STALE_DURATION_GUARD_MS = 2_500L
        private const val STALE_DURATION_MIN_POSITION_MS = 1_500L
        private const val STALE_DURATION_AUTH_TOLERANCE_MS = 3_000L

        internal fun isStalePolledDuration(
            audioDur: Long,
            previousTrackDurationMs: Long,
            authoritativeDurationMs: Long,
            positionMs: Long,
            inTransitionWindow: Boolean,
        ): Boolean {
            if (audioDur <= 0L || previousTrackDurationMs <= 0L || audioDur != previousTrackDurationMs) {
                return false
            }
            val contradictsAuthoritative = authoritativeDurationMs > 0L &&
                kotlin.math.abs(audioDur - authoritativeDurationMs) > STALE_DURATION_AUTH_TOLERANCE_MS
            return inTransitionWindow || positionMs < STALE_DURATION_MIN_POSITION_MS || contradictsAuthoritative
        }
    }

    init {
        applyEffectiveVolume()

        systemMediaControls.initialize(
            onPlay = ::play,
            onPause = ::pause,
            onTogglePlayPause = ::togglePlayPause,
            onNext = { playNextTrack() },
            onPrev = { playPrevTrack() },
            onSeek = { seekTo(it) },
            onRepeatModeChanged = { mode ->
                scope.launch { setRepeatMode(mode) }
            },
            onShuffleChanged = { enabled ->
                scope.launch { setShuffleEnabled(enabled) }
            },
        )
        systemMediaControls.updateRepeatMode(queueManager.repeatMode)
        systemMediaControls.updateShuffleState(queueManager.isShuffleEnabled)

        audioPlayer.setOnCompletionListener {
            if (!hasTriggeredAutoAdvance) {
                handleTrackFinished(isNaturalCompletion = true)
            }
        }

        // Аппаратный тайм-обсервер надёжно срабатывает в фоне и при выключенном экране на iOS.
        audioPlayer.setOnNearEndListener {
            scope.launch {
                if (shouldSkipEarlyAutoAdvance()) return@launch
                val totalDur = if (durationMs > 0) durationMs else audioPlayer.getDurationMs()
                val effectiveCrossfadeMs = effectiveCrossfadeMs(totalDur)

                if (!hasTriggeredAutoAdvance && !isSeeking && isPlaying && !isPaused && totalDur > 6000L) {
                    hasTriggeredAutoAdvance = true
                    if (effectiveCrossfadeMs > 0L) {
                        transitionLead.onTransitionRequested(isNextTrackLocal(), isNextTrackPreloaded())
                    }
                    println("PlaybackManager: 📻 Аппаратный TimeObserver: автопереход к следующему треку (кроссфейд: ${effectiveCrossfadeMs}мс)")
                    advanceAfterTrackEnd(crossfadeMs = effectiveCrossfadeMs)
                }
            }
        }

        audioPlayer.setOnPlaybackStartedListener {
            val startedId = trackId
            scope.launch {
                if (startedId != null) {
                    val isNewTrackStart = listenTracker.activeTrackId != startedId
                    if (isNewTrackStart) {
                        if (listenTracker.activeTrackId != null) {
                            flushPlaybackOutcome(
                                completed = false,
                                endReason = if (wasInterruptedBySystem) PlaybackEndReason.FOCUS_LOSS else PlaybackEndReason.USER_PICKED_OTHER,
                            )
                        }
                        listenTracker.startConfirmedPlay(
                            trackId = startedId,
                            filePath = currentPlayingFilePath,
                            artist = artistName,
                            title = trackTitle,
                            durationMs = durationMs,
                        )
                        onPlaybackConfirmed?.invoke(startedId)
                        if (currentPlayingFilePath == null) {
                            planNextAndPreload()
                        }
                    } else {
                        listenTracker.onPlaybackResumed(durationMs)
                    }
                }
                transitionLead.onPlaybackStarted()
                resetLoadingFlags()
                isPlaying = true
                isPaused = false
                releasePlaybackWakeLock()
                systemMediaControls.updatePlaybackState(true, false, positionMs)
                progressMonitor.start()
            }
        }

        audioPlayer.setOnErrorListener { errorMsg ->
            playbackErrorSequence++
            errorHandlingJob?.cancel()
            errorHandlingJob = scope.launch {
                handlePlaybackError(errorMsg)
            }
        }

        audioPlayer.setOnInterruptionListener { shouldPause, canResume ->
            scope.launch {
                if (shouldPause) {
                    if (!canResume) wasInterruptedBySystem = false
                    if (isPlaying && !isPaused) {
                        positionMs = audioPlayer.getCurrentPositionMs()
                        audioPlayer.pause()
                        isPaused = true
                        wasInterruptedBySystem = canResume
                        systemMediaControls.updatePlaybackState(isPlaying = false, isPaused = true, positionMs)
                    }
                } else {
                    val shouldResume = wasInterruptedBySystem && isPaused && canResume
                    wasInterruptedBySystem = false
                    if (shouldResume) resumePausedPlayback()
                }
            }
        }

        try {
            LocalStreamProxy.start(
                repository = repository,
                getMusicStoragePath = localTrackResolver.getMusicStoragePath,
                isRecordToDisk = isRecordToDisk,
                isRecordOnlyListened = { isRecordOnlyListened() },
                onTrackSaved = { savedTrackId, filePath ->
                    if (trackId == savedTrackId) {
                        currentPlayingFilePath = filePath
                        currentPlayingSizeBytes = getFileSize(filePath).takeIf { it > 0 }
                    }
                    scope.launch {
                        val savedInfo = findTrackInfo(savedTrackId)
                        val savedArtist = savedInfo?.artists?.joinToString(", ") { it.name }.orEmpty()
                            .ifBlank { if (trackId == savedTrackId) artistName else "" }
                        val savedTitle = savedInfo?.title.orEmpty()
                            .ifBlank { if (trackId == savedTrackId) trackTitle else "" }
                        trackLoudnessStore?.recordSavedTrack(
                            filePath = filePath,
                            artist = savedArtist,
                            title = savedTitle,
                            loudnessDb = loudnessController.cachedLoudnessDb(savedTrackId),
                            r128 = savedInfo?.r128,
                        )
                    }
                    onTrackSavedToDisk?.invoke()
                },
                onStreamReadFailed = { failedTrackId ->
                    scope.launch {
                        errorRecovery.reportStreamReadFailure(
                            failedTrackId = failedTrackId,
                            currentTrackId = trackId,
                            currentPlayingFilePath = currentPlayingFilePath,
                            isPlaying = isPlaying,
                            isPlayLoading = isPlayLoading,
                        )
                    }
                },
                onStreamInitFailed = { failedTrackId, errorMessage ->
                    recordStreamInitFailure(failedTrackId, errorMessage)
                },
                onStreamMetaResolved = { resolvedTrackId, meta ->
                    handleStreamMetaResolved(resolvedTrackId, meta)
                },
            )
        } catch (e: Throwable) {
            println("PlaybackManager: Ошибка запуска LocalStreamProxy: ${e.message}")
        }
    }

    fun setAppForeground(inForeground: Boolean) {
        appInForeground = inForeground
    }

    fun currentTrackListenedMs(): Long =
        listenTracker.currentListenedMs(positionMs, isPlaying, isPaused)

    fun currentTrackInteractionSnapshot(): PlaybackInteractionSnapshot =
        listenTracker.interactionSnapshot(
            fallbackTrackId = trackId,
            fallbackPositionMs = positionMs,
            fallbackDurationMs = durationMs,
            isPlaying = isPlaying,
            isPaused = isPaused,
            isForeground = appInForeground,
        )

    fun lastFlushedOutcomeFor(targetTrackId: String?): PlaybackOutcomeDetails? =
        listenTracker.lastFlushedOutcomeFor(targetTrackId)

    private fun flushPlaybackOutcome(completed: Boolean, endReason: PlaybackEndReason) {
        val flushed = listenTracker.flush(
            completed = completed,
            endReason = endReason,
            fallbackDurationMs = durationMs,
            isPlaying = isPlaying,
            isPaused = isPaused,
            isForeground = appInForeground,
        ) ?: return
        if (flushed.trackId == trackId && flushed.title.isNotBlank()) {
            audioPlayer.snapshotAudioFeatures()?.let { features ->
                trackLoudnessStore?.recordAudioFeatures(
                    filePath = flushed.filePath,
                    artist = flushed.artist,
                    title = flushed.title,
                    features = features,
                )
            }
        }
        val details = flushed.details
        onPlaybackOutcome?.invoke(flushed.trackId, details.listenedMs, details.durationMs, details.isValidCompletion)
        onPlaybackOutcomeDetails?.invoke(details)
    }

    suspend fun restoreUpNextQueue() {
        val saved = queuePersistence.load()
        if (saved != null && upNextQueue.state == UpNextState()) {
            upNextQueue.restore(saved)
            queueManager.playedInCycleTrackIds.addAll(saved.shuffleCycle)
            restoringUpNext = saved.current?.inserted == true
            if (restoringUpNext) saved.current?.track?.let { setInitialTrack(it) }
        }
        queuePersistence.startAutoSave(upNextQueue)
    }

    fun addToUpNext(track: FullTrackInfo, first: Boolean = false) {
        val state = upNextQueue.state
        if (state.pending.isEmpty() && !state.suspended && state.forward.isEmpty()) {
            val resume = navigator.calculateResumeTrack(trackId)
            upNextQueue.prepareResume(resume, trackId, queueManager.playedInCycleTrackIds)
        }
        upNextQueue.add(track, first)
        refreshUpNextPreload()
    }

    fun refreshUpNextPreload() {
        preloader.cancel()
        preloader.clearAudio()
        plannedNextTrack = null
        plannedNextTrack = calculateNextTrackCandidate()
        if (isPlaying) schedulePreload()
    }

    fun clearUpNextForSelection() {
        restoringUpNext = false
        upNextQueue.reset()
        plannedNextTrack = null
    }

    private fun playUpNextTrack(track: FullTrackInfo, source: TrackPlaySource, crossfadeMs: Long = 0L) {
        val waveIndex = waveBridge?.waveTracks?.indexOfFirst { PlaybackQueueManager.isSameTrack(it, track.id) } ?: -1
        val bridge = waveBridge
        if (bridge?.isWaveMode == true && upNextQueue.state.current?.inserted == false) {
            if (source != TrackPlaySource.PREV && PlaybackQueueManager.isSameTrack(track, bridge.getForwardWaveTrackCandidate()?.id)) {
                bridge.playNextWaveTrack(crossfadeMs, source)
                return
            }
            if (waveIndex >= 0) {
                if (source == TrackPlaySource.PLAY) {
                    bridge.playWaveTrackManually(waveIndex, source, crossfadeMs)
                } else {
                    bridge.playWaveTrack(waveIndex, source, crossfadeMs)
                }
                return
            }
        }
        playTrack(
            track.id,
            track.title,
            track.artists.joinToString { it.name },
            targetAlbumId = track.albums.firstOrNull()?.id,
            targetCoverUri = track.coverUri,
            isManualSelection = false,
            source = source,
            crossfadeMs = crossfadeMs,
            queueSelection = true,
        )
    }

    internal fun advanceAfterTrackEnd(prevId: String? = trackId, crossfadeMs: Long, finished: Boolean = true) {
        if (finished && queueManager.repeatMode == PlaybackRepeatMode.ONE && prevId != null) {
            if (prevId == listenTracker.activeTrackId) {
                listenTracker.recordRepeatCycleCompletion()
            }
            repeatTrack(prevId)
            return
        }
        if (prevId != null && prevId == listenTracker.activeTrackId) {
            flushPlaybackOutcome(
                completed = finished,
                endReason = if (finished) PlaybackEndReason.NATURAL_END else PlaybackEndReason.STREAM_ERROR,
            )
        }
        val bridge = waveBridge
        if (bridge?.isWaveMode == true && !navigator.hasUpNextTransition) {
            if (finished) {
                bridge.onWaveTrackFinished(crossfadeMs)
            } else {
                bridge.playNextWaveTrack(crossfadeMs, TrackPlaySource.PLAY)
            }
            return
        }
        if (finished && bridge?.isWaveMode == true && !isPlayingUpNextTrack) {
            bridge.reportWaveTrackFinished(prevId)
        }
        playNextTrack(prevId, source = TrackPlaySource.PLAY, crossfadeMs = crossfadeMs, isAutoAdvance = true)
    }

    private fun repeatTrack(targetTrackId: String) {
        val info = findTrackInfo(targetTrackId)
        val title = info?.title?.takeIf { it.isNotBlank() } ?: trackTitle
        val artist = info?.artists?.joinToString { it.name }?.takeIf { it.isNotBlank() } ?: artistName
        val resolvedAlbumId = info?.albums?.firstOrNull()?.id ?: albumId
        val resolvedCoverUri = info?.coverUri ?: coverUri
        val isWave = waveBridge?.isWaveMode == true && !isPlayingUpNextTrack
        playTrack(
            targetTrackId = targetTrackId,
            targetTrackTitle = title,
            targetArtistName = artist,
            targetAlbumId = resolvedAlbumId,
            targetCoverUri = resolvedCoverUri,
            isManualSelection = false,
            isWave = isWave,
            source = TrackPlaySource.PLAY,
            crossfadeMs = 0L,
            queueSelection = isPlayingUpNextTrack,
            isRepeatRestart = true,
        )
    }

    private fun stopAtEndOfQueue(lastTrackId: String?) {
        progressMonitor.cancel()
        audioPlayer.stop()
        isPlaying = false
        isPaused = false
        if (trackId == null && lastTrackId != null) {
            trackId = lastTrackId
        }
        positionMs = 0L
        hasTriggeredAutoAdvance = false
        resetLoadingFlags()
        releasePlaybackWakeLock()
        systemMediaControls.updatePlaybackState(false, false, 0L)
    }

    internal fun shouldSkipEarlyAutoAdvance(): Boolean {
        if (shouldStopAtTrackEnd?.invoke() == true) return true
        if (queueManager.repeatMode == PlaybackRepeatMode.ONE) return true
        if (queueManager.repeatMode == PlaybackRepeatMode.OFF && waveBridge?.isWaveMode != true) {
            if (navigator.planNext(trackId) == NavigationTarget.None) return true
        }
        return false
    }

    internal fun flushNotInMoodOutcome(targetTrackId: String, stopAudio: Boolean = false) {
        if (listenTracker.isSameActiveTrack(targetTrackId)) {
            flushPlaybackOutcome(completed = false, endReason = PlaybackEndReason.NOT_IN_MOOD)
        }
        if (stopAudio) {
            stopActiveAudioForTrackSwitch()
        }
    }

    private fun stopActiveAudioForTrackSwitch() {
        progressMonitor.cancel()
        audioPlayer.stop()
        isPlaying = false
        isPaused = false
        positionMs = 0L
        currentPlayingFilePath = null
        currentPlayingSizeBytes = null
        bitrate = null
        isCurrentTrackHQ = false
        isCurrentStreamOverridden = false
        isCurrentStreamRemoteFallback = false
        // Оставляем PAUSED на время переключения, чтобы не гасить Android foreground service между треками.
        systemMediaControls.updatePlaybackState(false, true, 0L)
    }

    private fun stopStalePlaybackAfterFailedSwitch() {
        stopActiveAudioForTrackSwitch()
        systemMediaControls.updateMetadata(
            title = trackTitle,
            artist = artistName,
            album = "",
            durationMs = durationMs,
            trackId = trackId,
            coverUri = coverUri,
            isLiked = isTrackLiked?.invoke(trackId) == true,
        )
        systemMediaControls.updatePlaybackState(false, false, 0L)
    }

    private fun skipFailedUpNext(id: String) {
        if (upNextQueue.state.current?.inserted == true && upNextQueue.state.current?.track?.id == id) {
            upNextQueue.discardFailedCurrent()
            scope.launch { playNextTrack(id, TrackPlaySource.PLAY) }
        }
    }

    fun clearResolvedStreamMetaCache() = loudnessController.clearResolvedStreamMetaCache()

    internal fun recordStreamInitFailure(failedTrackId: String, errorMessage: String?) =
        errorRecovery.recordStreamInitFailure(failedTrackId, errorMessage)

    internal fun hasLocalFile(track: FullTrackInfo): Boolean {
        if (track.id.startsWith("local:")) return true
        val artist = track.artists.joinToString { it.name }.trim()
        val title = track.title.trim()
        return localTrackResolver.findLocalTrackFile(track.id, artist, title, getSelectedQuality()) != null
    }

    fun changeVolume(newVolume: Float) {
        volume = newVolume
        applyEffectiveVolume()
        saveAppConfig(AppConfigKeys.PLAYER_VOLUME, newVolume.toString())
    }

    internal fun setSleepFadeMultiplier(multiplier: Float) {
        sleepFadeMultiplier = multiplier.coerceIn(0f, 1f)
        applyEffectiveVolume()
    }

    private fun applyEffectiveVolume() {
        audioPlayer.setVolume((volume * sleepFadeMultiplier).coerceIn(0f, 1f))
    }

    fun changeCrossfade(seconds: Int) {
        val clamped = seconds.coerceIn(0, 12)
        crossfadeSeconds = clamped
        saveAppConfig(AppConfigKeys.PLAYER_CROSSFADE_SECONDS, clamped.toString())
    }

    fun toggleYouTubeVolumeNormalization(enabled: Boolean) =
        loudnessController.toggleYouTubeVolumeNormalization(enabled)

    fun toggleYandexVolumeNormalization(enabled: Boolean) =
        loudnessController.toggleYandexVolumeNormalization(enabled)

    fun updateYouTubeLoudnessOffsetDb(offsetDb: Float) =
        loudnessController.updateYouTubeLoudnessOffsetDb(offsetDb)

    fun updateYandexLoudnessOffsetDb(offsetDb: Float) =
        loudnessController.updateYandexLoudnessOffsetDb(offsetDb)

    internal fun resolveKnownDurationMs(vararg trackIds: String): Long =
        loudnessController.resolveKnownDurationMs(*trackIds)

    internal fun handleStreamMetaResolved(resolvedTrackId: String, meta: TrackStreamMeta) {
        if (isYouTubeTrackId(resolvedTrackId) && !meta.isRemoteAudioFallback) {
            onYouTubeAvailable?.invoke()
        }
        val loudnessDb = meta.loudnessDb
        val metaDurationMs = meta.durationMs?.takeIf { it > 0L }
        val metaCoverUrl = meta.resolvedCoverUrl?.trim()?.takeIf {
            it.startsWith("http://") || it.startsWith("https://")
        }
        if (metaCoverUrl != null) {
            CoverImageLoader.prefetch(metaCoverUrl)
        }
        val streamInfo = ResolvedStreamInfo(
            isExternalOverride = meta.isExternalOverride,
            isRemoteAudioFallback = meta.isRemoteAudioFallback,
            totalSizeBytes = meta.totalSizeBytes,
            bitrate = meta.bitrate,
        )
        scope.launch {
            loudnessController.cacheStreamInfo(resolvedTrackId, streamInfo)
            recordResolvedRemoteFallback(resolvedTrackId, meta.isRemoteAudioFallback)

            val isCurrentTrack = PlaybackQueueManager.isSameTrackId(trackId, resolvedTrackId)
            if (isCurrentTrack) {
                applyResolvedStreamInfo(streamInfo, metaDurationMs)
                if (metaCoverUrl != null && (coverUri.isNullOrBlank() || isYouTubeMediaUrl(coverUri!!))) {
                    coverUri = metaCoverUrl
                    findTrackInfo(resolvedTrackId)?.copy(coverUri = metaCoverUrl)
                        ?.let { onTrackMetadataChanged?.invoke(it) }
                    systemMediaControls.updateMetadata(
                        title = trackTitle,
                        artist = artistName,
                        album = "",
                        durationMs = durationMs,
                        trackId = trackId,
                        coverUri = coverUri,
                        isLiked = isTrackLiked?.invoke(trackId) == true,
                    )
                }
            }
            if (loudnessDb != null && loudnessDb.isFinite()) {
                loudnessController.rememberLoudnessDb(resolvedTrackId, loudnessDb)
                if (isCurrentTrack) {
                    loudnessController.applyTrackNormalizationGain(resolvedTrackId, loudnessDb)
                }
            }
            if (metaDurationMs != null) {
                loudnessController.rememberDurationMs(resolvedTrackId, metaDurationMs)
                if (isCurrentTrack) {
                    authoritativeDurationMs = metaDurationMs
                    if (durationMs != metaDurationMs) {
                        durationMs = metaDurationMs
                        listenTracker.updateDurationIfExactActive(resolvedTrackId, metaDurationMs)
                        findTrackInfo(resolvedTrackId)?.copy(durationMs = metaDurationMs)
                            ?.let { onTrackMetadataChanged?.invoke(it) }
                        systemMediaControls.updateMetadata(
                            title = trackTitle,
                            artist = artistName,
                            album = "",
                            durationMs = durationMs,
                            trackId = trackId,
                            coverUri = coverUri,
                            isLiked = isTrackLiked?.invoke(trackId) == true,
                        )
                    }
                    applyResolvedStreamInfo(streamInfo, metaDurationMs)
                }
            }
        }
    }

    private fun applyResolvedStreamInfo(info: ResolvedStreamInfo, knownDurationMs: Long? = null) {
        isCurrentStreamOverridden = info.isExternalOverride
        isCurrentStreamRemoteFallback = info.isRemoteAudioFallback
        if (info.totalSizeBytes > 0L) {
            currentPlayingSizeBytes = info.totalSizeBytes
        }
        val effectiveDuration = knownDurationMs?.takeIf { it > 0L } ?: durationMs.takeIf { it > 0L }
        val resolvedBitrate = info.bitrate?.takeIf { it > 0 }
            ?: if (info.totalSizeBytes > 0L && effectiveDuration != null) {
                DownloadedAudioWriter.bitrateFromSize(info.totalSizeBytes, effectiveDuration)
            } else {
                null
            }
        if (resolvedBitrate != null && resolvedBitrate > 0) {
            bitrate = resolvedBitrate
            isCurrentTrackHQ = resolvedBitrate >= 256
        }
    }

    internal fun updatePolledPosition(pos: Long) {
        positionMs = pos
    }

    internal fun syncPolledDuration(audioDur: Long) {
        if (audioDur <= 0L) return
        if (isStalePolledDuration(
                audioDur = audioDur,
                previousTrackDurationMs = previousTrackDurationMs,
                authoritativeDurationMs = authoritativeDurationMs,
                positionMs = positionMs,
                inTransitionWindow = currentTimeMillis() < trackDurationGuardUntilMs,
            )
        ) {
            return
        }
        val isAnomalousPlayerDuration = authoritativeDurationMs > 0L &&
            audioDur > (authoritativeDurationMs * 1.35).toLong()
        if (durationMs != audioDur && !isAnomalousPlayerDuration) {
            durationMs = audioDur
            trackId?.let { id ->
                findTrackInfo(id)?.copy(durationMs = audioDur)?.let { onTrackMetadataChanged?.invoke(it) }
            }
            systemMediaControls.updateMetadata(
                title = trackTitle,
                artist = artistName,
                album = "",
                durationMs = durationMs,
                trackId = trackId,
                coverUri = coverUri,
                isLiked = isTrackLiked?.invoke(trackId) == true,
            )
        }
    }

    private fun noteTrackDurationTransition(nextTrackId: String, knownDuration: Long) {
        if (trackId != null && trackId != nextTrackId && durationMs > 0L) {
            previousTrackDurationMs = durationMs
            trackDurationGuardUntilMs = currentTimeMillis() + STALE_DURATION_GUARD_MS
        }
        durationMs = knownDuration
        authoritativeDurationMs = knownDuration
    }

    internal fun updateBackfilledBitrate(value: Int?) {
        bitrate = value
    }

    internal fun syncUnexpectedPause(pos: Long) {
        positionMs = pos
        isPaused = true
        systemMediaControls.updatePlaybackState(isPlaying = false, isPaused = true, positionMs)
    }

    fun toggleShuffle() {
        queueManager.toggleShuffle()
        onShuffleUpdated()
    }

    fun setShuffleEnabled(enabled: Boolean) {
        if (queueManager.isShuffleEnabled == enabled) return
        queueManager.setShuffle(enabled)
        onShuffleUpdated()
    }

    private fun onShuffleUpdated() {
        systemMediaControls.updateShuffleState(queueManager.isShuffleEnabled)
        upNextQueue.captureShuffleCycle(queueManager.playedInCycleTrackIds)
        preloader.cancel()
        preloader.clearAudio()
        queueManager.plannedNextTrack = null
        queueManager.plannedNextTrack = calculateNextTrackCandidate()
        if (isPlaying) {
            schedulePreload()
        }
    }

    fun cycleRepeatMode(): PlaybackRepeatMode {
        val next = queueManager.cycleRepeatMode()
        onRepeatModeUpdated(next)
        return next
    }

    fun setRepeatMode(mode: PlaybackRepeatMode) {
        if (queueManager.repeatMode == mode) return
        queueManager.setRepeat(mode)
        onRepeatModeUpdated(mode)
    }

    private fun onRepeatModeUpdated(mode: PlaybackRepeatMode) {
        systemMediaControls.updateRepeatMode(mode)
        preloader.cancel()
        preloader.clearAudio()
        queueManager.plannedNextTrack = null
        queueManager.plannedNextTrack = calculateNextTrackCandidate()
        if (isPlaying) {
            schedulePreload()
        }
    }

    fun setLoadingFlags(next: Boolean, prev: Boolean, play: Boolean) {
        isNextLoading = next
        isPrevLoading = prev
        isPlayLoading = play
    }

    internal fun setLoadingFor(source: TrackPlaySource) = setLoadingFlags(
        next = source == TrackPlaySource.NEXT,
        prev = source == TrackPlaySource.PREV,
        play = source == TrackPlaySource.PLAY,
    )

    fun resetLoadingFlags() {
        isNextLoading = false
        isPrevLoading = false
        isPlayLoading = false
    }

    fun updateCurrentPlayingFilePath(path: String?) {
        currentPlayingFilePath = path
    }

    fun stopPlayback() {
        val endReason = if (wasInterruptedBySystem) PlaybackEndReason.FOCUS_LOSS else PlaybackEndReason.STOPPED_OR_CLOSED
        wasInterruptedBySystem = false
        hasTriggeredAutoAdvance = false
        lastPrevClickTimestamp = 0L
        flushPlaybackOutcome(completed = false, endReason = endReason)
        playTrackJob?.cancel()
        playTrackJob = null
        errorHandlingJob?.cancel()
        errorHandlingJob = null
        errorRecovery.resetOnStop()
        resetLoadingFlags()
        progressMonitor.cancel()
        audioPlayer.stop()
        releasePlaybackWakeLock()
        isPlaying = false
        isPaused = false
        trackId = null
        albumId = null
        positionMs = 0L
        durationMs = 0L
        authoritativeDurationMs = 0L
        previousTrackDurationMs = 0L
        trackDurationGuardUntilMs = 0L
        trackTitle = ""
        artistName = ""
        bitrate = null
        currentPlayingFilePath = null
        currentPlayingSizeBytes = null
        isCurrentTrackHQ = false
        isCurrentStreamOverridden = false
        isCurrentStreamRemoteFallback = false
        preloader.reset()
        queueManager.clearAll()
        systemMediaControls.clear()
    }

    fun seekTo(position: Long) {
        val safePos = position.coerceAtLeast(0L)
        val prevPos = positionMs
        listenTracker.recordSeek(trackId, prevPos, safePos)
        lastSeekTimestamp = currentTimeMillis()
        isSeeking = true
        hasTriggeredAutoAdvance = false
        try {
            AudioVisualizer.resetTrackAudibility()
        } catch (_: Throwable) {}
        try {
            audioPlayer.seekTo(safePos)
            positionMs = safePos
            systemMediaControls.updatePlaybackState(isPlaying, isPaused, safePos)
        } catch (t: Throwable) {
            println("PlaybackManager: Ошибка seekTo: ${t.message}")
        } finally {
            scope.launch {
                delay(700)
                if (currentTimeMillis() - lastSeekTimestamp >= 600) {
                    isSeeking = false
                }
            }
        }
    }

    fun togglePlayPause() {
        if (isPlaying && !isPaused) pause() else play()
    }

    internal fun pause() {
        wasInterruptedBySystem = false
        if (!isPlaying || isPaused) {
            AppLogger.d("PlaybackManager", "pause() пропуск: isPlaying=$isPlaying, isPaused=$isPaused")
            return
        }
        AppLogger.d("PlaybackManager", "pause(): trackId=$trackId, pos=$positionMs")
        positionMs = audioPlayer.getCurrentPositionMs()
        audioPlayer.pause()
        isPaused = true
        systemMediaControls.updatePlaybackState(false, true, positionMs)
    }

    internal fun play() {
        wasInterruptedBySystem = false
        if (isPlaying && !isPaused) {
            AppLogger.d("PlaybackManager", "play() пропуск: уже играет")
            return
        }
        if (isPaused) {
            AppLogger.d("PlaybackManager", "play() -> resumePausedPlayback (trackId=$trackId, pos=$positionMs)")
            resumePausedPlayback()
            return
        }
        if (isPlayLoading || isNextLoading || isPrevLoading) {
            AppLogger.d("PlaybackManager", "play() пропуск: loading(play=$isPlayLoading, next=$isNextLoading, prev=$isPrevLoading)")
            return
        }
        AppLogger.d("PlaybackManager", "play() старт: trackId=$trackId")
        if (trackId == null) {
            if (upNextQueue.state.pending.isNotEmpty()) {
                playNextTrack(source = TrackPlaySource.PLAY)
                return
            }
            waveBridge?.resumeOrLoadWave(true, TrackPlaySource.PLAY)
        } else if (waveBridge?.isWaveMode == true && upNextQueue.state.current?.inserted != true &&
            waveBridge.waveTracks.getOrNull(waveBridge.waveCurrentIndex)?.id == trackId
        ) {
            waveBridge.playWaveTrack(waveBridge.waveCurrentIndex, TrackPlaySource.PLAY)
        } else {
            isPlayLoading = true
            playTrack(
                targetTrackId = trackId!!,
                targetTrackTitle = trackTitle,
                targetArtistName = artistName,
                targetAlbumId = albumId,
                isManualSelection = false,
                source = TrackPlaySource.PLAY,
                queueSelection = upNextQueue.state.current?.inserted == true,
            )
        }
    }

    private fun resumePausedPlayback() {
        onPlaybackResumedOrStarted?.invoke()
        if (!audioPlayer.resume()) {
            AppLogger.w("PlaybackManager", "resumePausedPlayback: audioPlayer.resume() вернул false (trackId=$trackId, pos=$positionMs)")
            return
        }
        isPaused = false
        systemMediaControls.updatePlaybackState(true, false, positionMs)
        progressMonitor.start()
    }

    fun setInitialTrack(initial: FullTrackInfo) {
        val track = if (restoringUpNext) upNextQueue.state.current?.track ?: initial else initial
        if (!restoringUpNext) upNextQueue.restoreOriginalTrack(initial)
        trackId = track.id
        trackTitle = track.title
        artistName = track.artists.joinToString { it.name }.ifBlank { "Unknown Artist" }
        albumId = track.albums.firstOrNull()?.id
        durationMs = track.durationMs
        authoritativeDurationMs = track.durationMs.takeIf { it > 0L } ?: 0L
        positionMs = 0L
        coverUri = resolveTrackCoverUri(track.coverUri, track.id)
        isPlaying = false
        isPaused = false
    }

    internal fun refreshRestoredTrackMetadata(track: FullTrackInfo) {
        if (trackId != track.id) return
        upNextQueue.restoreOriginalTrack(track)
        if (track.durationMs > 0L) durationMs = track.durationMs
        if (track.title.isNotBlank()) trackTitle = track.title
        if (track.artists.isNotEmpty()) artistName = track.artists.joinToString { it.name }
        albumId = track.albums.firstOrNull()?.id ?: albumId
        coverUri = resolveTrackCoverUri(track.coverUri ?: coverUri, track.id)
        onTrackMetadataChanged?.invoke(track)
        if (isPlaying || isPaused) {
            systemMediaControls.updateMetadata(
                trackTitle,
                artistName,
                "",
                durationMs,
                trackId,
                coverUri,
                isLiked = isTrackLiked?.invoke(trackId) == true,
            )
        }
    }

    fun sanitizeKeepSpaces(input: String): String = LocalTrackResolver.sanitizeKeepSpaces(input)

    fun findTrackInfo(targetTrackId: String): FullTrackInfo? {
        val cleanTarget = targetTrackId.removePrefix("local:")
        fun matches(it: FullTrackInfo): Boolean {
            return it.id == targetTrackId || it.realId == targetTrackId ||
                it.id.removePrefix("local:") == cleanTarget ||
                it.realId?.removePrefix("local:") == cleanTarget
        }
        val bridge = waveBridge
        return upNextQueue.findTrack(targetTrackId)
            ?: (if (bridge?.isWaveMode == true) bridge.waveTracks.firstOrNull(::matches) else null)
            ?: queueSource.findLoadedTrack(targetTrackId)
            ?: (if (bridge?.isWaveMode != true) bridge?.waveTracks?.firstOrNull(::matches) else null)
            ?: queueSource.getSearchTracks().firstOrNull(::matches)
            ?: standaloneTrack?.takeIf(::matches)
    }

    fun playTrack(
        targetTrackId: String,
        targetTrackTitle: String,
        targetArtistName: String,
        targetAlbumId: Long? = null,
        targetCoverUri: String? = null,
        isManualSelection: Boolean = true,
        isWave: Boolean = false,
        source: TrackPlaySource = TrackPlaySource.PLAY,
        crossfadeMs: Long = 0L,
        queueSelection: Boolean = false,
        isRepeatRestart: Boolean = false,
    ) {
        if (listenTracker.activeTrackId != null && listenTracker.activeTrackId != targetTrackId) {
            val endReason = when {
                wasInterruptedBySystem -> PlaybackEndReason.FOCUS_LOSS
                isManualSelection -> PlaybackEndReason.USER_PICKED_OTHER
                source == TrackPlaySource.NEXT || source == TrackPlaySource.PREV || isWave -> PlaybackEndReason.USER_SKIP
                else -> PlaybackEndReason.USER_PICKED_OTHER
            }
            flushPlaybackOutcome(completed = false, endReason = endReason)
        } else if (!isRepeatRestart && listenTracker.activeTrackId != null && listenTracker.activeTrackId == targetTrackId) {
            listenTracker.recordReplayOnTrackRestart(positionMs, isPlaying, isPaused)
        }
        if (isManualSelection) {
            clearUpNextForSelection()
        }
        restoringUpNext = false
        if (!isManualSelection && !queueSelection && !isRepeatRestart) {
            val info = findTrackInfo(targetTrackId) ?: FullTrackInfo(id = targetTrackId, title = targetTrackTitle)
            upNextQueue.normalTrackSelected(info)
        }
        if (crossfadeMs <= 0L) {
            hasTriggeredAutoAdvance = false
            transitionLead.cancel()
        }
        errorRecovery.resetForNewTrack(isManualSelection)
        wasInterruptedBySystem = false
        onPlaybackResumedOrStarted?.invoke()
        progressMonitor.cancel()
        val effectiveCrossfade = if (crossfadeMs > 0L) crossfadeMs else 0L
        lastPrevClickTimestamp = 0L
        val cleanArtist = targetArtistName.trim()
        val cleanTitle = targetTrackTitle.trim()
        val targetInfo = findTrackInfo(targetTrackId)
        val resolvedAlbumId = targetAlbumId ?: targetInfo?.albums?.firstOrNull()?.id
        val knownDuration = resolveKnownDurationMs(targetTrackId)
        coverUri = resolveTrackCoverUri(targetCoverUri ?: targetInfo?.coverUri, targetTrackId)
        if (isManualSelection) {
            val currentId = trackId
            if (currentId != null && currentId != targetTrackId) {
                queueManager.recordPlayed(currentId)
                queueManager.clearForwardHistory()
            }
        }
        // Обновляем отображаемый трек сразу, чтобы быстрые свайпы и клики планировались уже от него, не дожидаясь IO.
        noteTrackDurationTransition(nextTrackId = targetTrackId, knownDuration = knownDuration)
        trackId = targetTrackId
        albumId = resolvedAlbumId
        trackTitle = cleanTitle
        artistName = cleanArtist
        positionMs = 0L

        playTrackJob?.cancel()
        errorHandlingJob?.cancel()
        errorHandlingJob = null
        preloader.cancel()
        AudioVisualizer.resetTrackAudibility()
        preloader.keepOnlyFor(targetTrackId)
        setLoadingFor(source)
        if (effectiveCrossfade <= 0L && (isPlaying || isPaused)) {
            stopActiveAudioForTrackSwitch()
        }

        var thisJob: Job? = null
        thisJob = scope.launch {
            val musicStoragePath = localTrackResolver.getMusicStoragePath()
            val selectedQuality = getSelectedQuality()
            var isStreamingStarted = false
            var playerStarted = false
            try {
                val preloaded = preloadedAudio
                val existingFilePath = withContext(DispatcherIO) {
                    preloaded?.filePath?.takeIf {
                        preloaded.trackId == targetTrackId && preloaded.quality == selectedQuality && localFileExists(it)
                    }
                        ?: targetInfo?.realId?.takeIf { isLocalTrackId(it) }?.removePrefix("local:")?.takeIf { localFileExists(it) }
                        ?: localTrackResolver.findLocalTrackFile(
                            trackId = targetTrackId,
                            artist = cleanArtist,
                            title = cleanTitle,
                            selectedQuality = selectedQuality,
                            version = targetInfo?.version,
                        )
                }

                if (existingFilePath != null) {
                    errorRecovery.consecutiveUnavailableSkips = 0
                    println("▶️ Играем с диска: $existingFilePath")
                    resetLoadingFlags()
                    trackId = targetTrackId
                    albumId = resolvedAlbumId
                    trackTitle = cleanTitle
                    artistName = cleanArtist
                    currentPlayingFilePath = existingFilePath
                    currentPlayingSizeBytes = withContext(DispatcherIO) { getFileSize(existingFilePath).takeIf { it > 0 } }
                    isCurrentTrackHQ = (selectedQuality == "2") && existingFilePath.contains("HQ", ignoreCase = true)
                    isCurrentStreamOverridden = false
                    isCurrentStreamRemoteFallback = false
                    val resolvedDur = resolveKnownDurationMs(targetTrackId)
                    positionMs = 0L
                    durationMs = resolvedDur
                    authoritativeDurationMs = resolvedDur
                    val errorSeqBeforePlay = playbackErrorSequence
                    loudnessController.startPlayerWithNormalization(targetTrackId, effectiveCrossfade) {
                        playerStarted = true
                        audioPlayer.playFromFile(existingFilePath, effectiveCrossfade)
                    }
                    if (playbackErrorSequence != errorSeqBeforePlay) {
                        return@launch
                    }
                    if (durationMs <= 0L) {
                        val playerDur = audioPlayer.getDurationMs()
                        val stalePlayerDur = isStalePolledDuration(
                            audioDur = playerDur,
                            previousTrackDurationMs = previousTrackDurationMs,
                            authoritativeDurationMs = authoritativeDurationMs,
                            positionMs = positionMs,
                            inTransitionWindow = true,
                        )
                        if (playerDur > 0L && !stalePlayerDur) {
                            durationMs = playerDur
                        } else {
                            try {
                                val localInfo = withContext(DispatcherIO) {
                                    getTracksFromLocalPaths(listOf(existingFilePath)).firstOrNull()
                                }
                                if (localInfo != null && localInfo.durationMs > 0L) {
                                    durationMs = localInfo.durationMs
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {}
                        }
                    }
                    if (coverUri.isNullOrBlank() || !repository.isImageUrlAllowed(coverUri!!)) {
                        coverUri = "local:$existingFilePath"
                    }
                    preloader.clearAudio()
                    finalizePlaybackStart(
                        startedTrackId = targetTrackId,
                        cleanTitle = cleanTitle,
                        cleanArtist = cleanArtist,
                        resolvedCoverUri = coverUri,
                        updateMediaControls = true,
                        notifyTrackStarted = { onTrackStarted?.invoke(targetTrackId, cleanTitle, cleanArtist, coverUri, isWave, source) },
                        preloadNext = true,
                    )
                    return@launch
                }

                if (targetTrackId.startsWith("local:")) {
                    onError("Локальный файл не найден на диске: ${targetTrackId.removePrefix("local:")}")
                    stopStalePlaybackAfterFailedSwitch()
                    skipFailedUpNext(targetTrackId)
                    releasePlaybackWakeLock()
                    resetLoadingFlags()
                    return@launch
                }

                var effectiveTrackId = targetTrackId
                var effectiveAlbumId = resolvedAlbumId

                when (
                    val resolution = errorRecovery.resolveBlockedExternalSource(
                        effectiveTrackId = effectiveTrackId,
                        cleanTitle = cleanTitle,
                        cleanArtist = cleanArtist,
                        knownDuration = knownDuration,
                        coverUri = coverUri,
                        targetInfo = targetInfo,
                        isManualSelection = isManualSelection,
                        isWave = isWave,
                        isUpNextInserted = upNextQueue.state.current?.inserted == true,
                        checkYouTubeAvailable = checkYouTubeAvailable,
                        isYouTubeEnabled = isYouTubeEnabled,
                        isSoundCloudEnabled = isSoundCloudEnabled,
                        resolveUnavailableExternalFallback = resolveUnavailableExternalFallback,
                    )
                ) {
                    ExternalSourceResolution.Proceed -> Unit
                    is ExternalSourceResolution.UseFallback -> {
                        val fallback = resolution.resolvedTrack
                        effectiveTrackId = fallback.id
                        effectiveAlbumId = fallback.albums.firstOrNull()?.id ?: effectiveAlbumId
                        if (coverUri.isNullOrBlank() || !repository.isImageUrlAllowed(coverUri!!)) {
                            coverUri = resolveTrackCoverUri(fallback.coverUri, fallback.id) ?: coverUri
                        }
                        if (durationMs <= 0L && fallback.durationMs > 0L) {
                            durationMs = fallback.durationMs
                            authoritativeDurationMs = fallback.durationMs
                        }
                        onTrackFallbackResolved?.invoke(targetTrackId, fallback)
                    }
                    ExternalSourceResolution.AutoSkip -> {
                        resetLoadingFlags()
                        releasePlaybackWakeLock()
                        playNextTrack(targetTrackId, source = TrackPlaySource.PLAY, crossfadeMs = 0L)
                        return@launch
                    }
                    is ExternalSourceResolution.Fail -> {
                        stopStalePlaybackAfterFailedSwitch()
                        resetLoadingFlags()
                        releasePlaybackWakeLock()
                        onError(resolution.message)
                        skipFailedUpNext(targetTrackId)
                        return@launch
                    }
                }

                val isPreloadedInMemory = preloaded?.trackId == effectiveTrackId &&
                    preloaded.quality == selectedQuality &&
                    preloaded.audioData != null

                if (!isPreloadedInMemory && LocalStreamProxy.isRunning()) {
                    isStreamingStarted = true
                    startProxyStream(
                        streamTrackId = effectiveTrackId,
                        fallbackDurationTrackId = targetTrackId,
                        resolvedAlbumId = effectiveAlbumId,
                        cleanTitle = cleanTitle,
                        cleanArtist = cleanArtist,
                        quality = selectedQuality,
                        crossfadeMs = effectiveCrossfade,
                        resolvedCoverUri = coverUri,
                        isWave = isWave,
                        source = source,
                        deferPreloadUntilStarted = true,
                        onPlayerStarted = { playerStarted = true },
                    )
                    return@launch
                }

                val audioData = if (isPreloadedInMemory) {
                    println("⚡ [Предзагрузка] Используем готовое аудио из памяти для: $cleanTitle")
                    preloaded.audioData
                } else {
                    repository.downloadTrackAudio(effectiveTrackId, quality = selectedQuality)
                }
                preloader.clearAudio()

                trackId = effectiveTrackId
                albumId = effectiveAlbumId
                trackTitle = cleanTitle
                artistName = cleanArtist
                applyDownloadedAudioInfo(audioData, effectiveTrackId, selectedQuality)

                val errorSeqBeforePlay = playbackErrorSequence
                saveAndPlayDownloadedAudio(
                    audioData = audioData,
                    forTrackId = effectiveTrackId,
                    cleanTitle = cleanTitle,
                    cleanArtist = cleanArtist,
                    quality = selectedQuality,
                    crossfadeMs = effectiveCrossfade,
                    canSaveToDisk = musicStoragePath.isNotBlank(),
                    invalidateLocalCache = true,
                    resolveSavedFile = true,
                    onPlayerStarted = { playerStarted = true },
                )
                if (playbackErrorSequence != errorSeqBeforePlay) {
                    return@launch
                }

                finalizePlaybackStart(
                    startedTrackId = effectiveTrackId,
                    cleanTitle = cleanTitle,
                    cleanArtist = cleanArtist,
                    resolvedCoverUri = coverUri,
                    updateMediaControls = true,
                    notifyTrackStarted = { onTrackStarted?.invoke(effectiveTrackId, cleanTitle, cleanArtist, coverUri, isWave, source) },
                    preloadNext = true,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!playerStarted) {
                    stopStalePlaybackAfterFailedSwitch()
                }
                releasePlaybackWakeLock()
                resetLoadingFlags()
                val errorMsg = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "Неизвестная ошибка"
                AppLogger.e("PlaybackManager", "Ошибка воспроизведения '$cleanTitle': $errorMsg", e)
                onError(if (looksLikeNetworkError(e)) NETWORK_ERROR_MESSAGE else "Ошибка воспроизведения: $errorMsg")
                skipFailedUpNext(targetTrackId)
            } finally {
                if (!isStreamingStarted) {
                    val currentJob = coroutineContext[Job]
                    if (currentJob == null || !currentJob.isCancelled || playTrackJob === currentJob || playTrackJob === thisJob) {
                        resetLoadingFlags()
                    }
                }
            }
        }
        playTrackJob = thisJob
    }

    fun playTrackForceLQ(
        targetTrackId: String,
        targetTrackTitle: String,
        targetArtistName: String,
        source: TrackPlaySource = TrackPlaySource.PLAY,
    ) {
        wasInterruptedBySystem = false
        errorRecovery.resetForLqFallback()
        playTrackJob?.cancel()
        errorHandlingJob?.cancel()
        errorHandlingJob = null
        setLoadingFor(source)
        var thisJob: Job? = null
        thisJob = scope.launch {
            val cleanArtist = targetArtistName.trim()
            val cleanTitle = targetTrackTitle.trim()
            val musicStoragePath = localTrackResolver.getMusicStoragePath()
            var playerStarted = false
            try {
                val existingFilePath = localTrackResolver.findLocalTrackFile(
                    trackId = targetTrackId,
                    artist = cleanArtist,
                    title = cleanTitle,
                    selectedQuality = "1",
                )
                val knownDuration = resolveKnownDurationMs(targetTrackId)

                if (existingFilePath != null) {
                    println("▶️ Играем LQ с диска: $existingFilePath")
                    resetLoadingFlags()
                    trackId = targetTrackId
                    trackTitle = cleanTitle
                    artistName = cleanArtist
                    currentPlayingFilePath = existingFilePath
                    isCurrentStreamOverridden = false
                    isCurrentStreamRemoteFallback = false
                    positionMs = 0L
                    durationMs = knownDuration
                    authoritativeDurationMs = knownDuration
                    currentPlayingSizeBytes = getFileSize(existingFilePath).takeIf { it > 0 }
                    bitrate = DownloadedAudioWriter.bitrateFromSize(currentPlayingSizeBytes, durationMs) ?: 192
                    val errorSeqBeforePlay = playbackErrorSequence
                    loudnessController.startPlayerWithNormalization(targetTrackId, 0L) {
                        playerStarted = true
                        audioPlayer.playFromFile(existingFilePath)
                    }
                    if (playbackErrorSequence != errorSeqBeforePlay) {
                        return@launch
                    }
                    if (coverUri.isNullOrBlank() || !repository.isImageUrlAllowed(coverUri!!)) {
                        coverUri = "local:$existingFilePath"
                    }
                    finalizePlaybackStart(
                        startedTrackId = targetTrackId,
                        cleanTitle = cleanTitle,
                        cleanArtist = cleanArtist,
                        resolvedCoverUri = coverUri,
                        updateMediaControls = false,
                        notifyTrackStarted = null,
                        preloadNext = true,
                    )
                    return@launch
                }

                if (LocalStreamProxy.isRunning()) {
                    val resolvedCoverUri = resolveTrackCoverUri(findTrackInfo(targetTrackId)?.coverUri, targetTrackId)
                    coverUri = resolvedCoverUri
                    startProxyStream(
                        streamTrackId = targetTrackId,
                        fallbackDurationTrackId = null,
                        resolvedAlbumId = albumId,
                        cleanTitle = cleanTitle,
                        cleanArtist = cleanArtist,
                        quality = "1",
                        crossfadeMs = 0L,
                        resolvedCoverUri = resolvedCoverUri,
                        isWave = waveBridge?.isWaveMode == true,
                        source = source,
                        deferPreloadUntilStarted = false,
                        onPlayerStarted = { playerStarted = true },
                    )
                    return@launch
                }

                println("📥 Скачиваем LQ трек...")
                val audioData = repository.downloadTrackAudio(targetTrackId, quality = "1")

                trackId = targetTrackId
                trackTitle = cleanTitle
                artistName = cleanArtist
                applyDownloadedAudioInfo(audioData, targetTrackId, quality = "1")

                val errorSeqBeforePlay = playbackErrorSequence
                saveAndPlayDownloadedAudio(
                    audioData = audioData,
                    forTrackId = targetTrackId,
                    cleanTitle = cleanTitle,
                    cleanArtist = cleanArtist,
                    quality = "1",
                    crossfadeMs = 0L,
                    canSaveToDisk = musicStoragePath.isNotBlank(),
                    invalidateLocalCache = false,
                    resolveSavedFile = true,
                    onPlayerStarted = { playerStarted = true },
                )
                if (playbackErrorSequence != errorSeqBeforePlay) {
                    return@launch
                }

                finalizePlaybackStart(
                    startedTrackId = targetTrackId,
                    cleanTitle = cleanTitle,
                    cleanArtist = cleanArtist,
                    resolvedCoverUri = coverUri,
                    updateMediaControls = false,
                    notifyTrackStarted = null,
                    preloadNext = true,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!playerStarted) {
                    stopStalePlaybackAfterFailedSwitch()
                }
                releasePlaybackWakeLock()
                resetLoadingFlags()
                AppLogger.e("PlaybackManager", "Ошибка LQ fallback: ${e.message}", e)
                onError("Ошибка LQ fallback: ${e.message}")
            } finally {
                val currentJob = coroutineContext[Job]
                if (currentJob == null || !currentJob.isCancelled || playTrackJob === currentJob || playTrackJob === thisJob) {
                    resetLoadingFlags()
                }
            }
        }
        playTrackJob = thisJob
    }

    internal suspend fun handlePlaybackError(errorMsg: String) {
        println("PlaybackManager: ⚠️ Ошибка воспроизведения: $errorMsg (trackId=$trackId, currentPlayingFilePath=$currentPlayingFilePath)")
        val currentId = trackId
        val currentTitle = trackTitle
        val currentArtist = artistName

        val initFailure = errorRecovery.recentInitFailureFor(currentId)
        // Если LocalStreamProxy только что не смог извлечь YouTube-поток, повторный downloadTrackAudio
        // прогонит те же профили во второй раз и усилит антибот-троттлинг.
        val skipRedundantYouTubeDownload = currentId != null &&
            isYouTubeTrackId(currentId) &&
            initFailure != null

        if (currentId != null &&
            !currentId.startsWith("local:") &&
            currentPlayingFilePath == null &&
            !errorRecovery.isFallbackDownloading &&
            !errorRecovery.hasAttemptedDirectDownload &&
            !skipRedundantYouTubeDownload
        ) {
            println("PlaybackManager: 🔄 Потоковое воспроизведение не удалось. Переключаемся на прямое скачивание для трека $currentTitle ($currentId)...")
            errorRecovery.isFallbackDownloading = true
            errorRecovery.hasAttemptedDirectDownload = true
            try {
                val selectedQuality = getSelectedQuality()
                val audioData = repository.downloadTrackAudio(currentId, quality = selectedQuality)

                if (trackId != currentId) {
                    println("PlaybackManager: Трек сменился во время фоллбэк-скачивания ($currentId -> $trackId), отменяем воспроизведение")
                    return
                }

                val cleanTitle = currentTitle.trim()
                val cleanArtist = currentArtist.trim()
                applyDownloadedAudioInfo(audioData, currentId, selectedQuality)

                val errorSeqBeforePlay = playbackErrorSequence
                saveAndPlayDownloadedAudio(
                    audioData = audioData,
                    forTrackId = currentId,
                    cleanTitle = cleanTitle,
                    cleanArtist = cleanArtist,
                    quality = selectedQuality,
                    crossfadeMs = 0L,
                    canSaveToDisk = true,
                    invalidateLocalCache = false,
                    resolveSavedFile = false,
                    onPlayerStarted = {},
                )
                if (playbackErrorSequence != errorSeqBeforePlay) {
                    return
                }

                finalizePlaybackStart(
                    startedTrackId = currentId,
                    cleanTitle = cleanTitle,
                    cleanArtist = cleanArtist,
                    resolvedCoverUri = coverUri,
                    updateMediaControls = true,
                    notifyTrackStarted = null,
                    preloadNext = true,
                )
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("PlaybackManager: ❌ Прямое скачивание после ошибки стриминга завершилось ошибкой: ${e.message}")
            } finally {
                errorRecovery.isFallbackDownloading = false
            }
        }

        if (currentId != null && trackId != currentId) {
            return
        }

        if (isCurrentTrackHQ &&
            currentId != null &&
            !currentId.startsWith("local:") &&
            !isExternalTrackId(currentId) &&
            !errorRecovery.hasAttemptedLqFallback
        ) {
            errorRecovery.hasAttemptedLqFallback = true
            isCurrentTrackHQ = false
            println("PlaybackManager: ♻️ Ошибка воспроизведения HQ -> страховочный fallback на LQ для $currentTitle ($currentId)")
            playTrackForceLQ(currentId, currentTitle, currentArtist, source = TrackPlaySource.PLAY)
            return
        }

        resetLoadingFlags()
        isPlaying = false
        isPaused = false
        releasePlaybackWakeLock()
        val fullError = errorRecovery.classifyPlaybackError(errorMsg, initFailure)
        if (currentId != null && currentId == listenTracker.activeTrackId) {
            flushPlaybackOutcome(completed = false, endReason = PlaybackEndReason.STREAM_ERROR)
        }
        AppLogger.e("PlaybackManager", fullError)
        onError(fullError)
        trackId?.let { skipFailedUpNext(it) }
    }

    fun handleTrackFinished(isNaturalCompletion: Boolean = false) {
        scope.launch {
            if (!isPlaying && !isNaturalCompletion) return@launch
            if (isSeeking) return@launch

            val wasAutoTriggered = hasTriggeredAutoAdvance
            hasTriggeredAutoAdvance = true
            acquirePlaybackWakeLock()

            progressMonitor.cancel()
            val prevId = trackId
            val prevTitle = trackTitle
            val prevArtist = artistName
            val prevPositionMs = positionMs
            val prevDurationMs = durationMs
            val interruptedByStreamFailure = errorRecovery.wasInterruptedByRecentStreamFailure(
                isNaturalCompletion = isNaturalCompletion,
                currentPlayingFilePath = currentPlayingFilePath,
                prevId = prevId,
                prevPositionMs = prevPositionMs,
                prevDurationMs = prevDurationMs,
            )
            if (prevId != null && isNaturalCompletion && !interruptedByStreamFailure &&
                onTrackNaturallyCompletedForSleepTimer?.invoke() == true
            ) {
                val allowCompleteSave = !isRecordOnlyListened() || listenTracker.hasReachedSaveThreshold(prevId)
                if (allowCompleteSave && LocalStreamProxy.isRunning()) {
                    LocalStreamProxy.onTrackCompleted(prevId, if (isCurrentTrackHQ) "2" else "1")
                }
                if (prevId == listenTracker.activeTrackId) {
                    flushPlaybackOutcome(completed = true, endReason = PlaybackEndReason.NATURAL_END)
                }
                if (waveBridge?.isWaveMode == true && !isPlayingUpNextTrack) {
                    waveBridge.reportWaveTrackFinished(prevId)
                }
                audioPlayer.stop()
                isPlaying = false
                isPaused = false
                positionMs = 0L
                hasTriggeredAutoAdvance = false
                systemMediaControls.updatePlaybackState(false, true, 0L)
                releasePlaybackWakeLock()
                return@launch
            }
            isPlaying = false
            if (!isNaturalCompletion || interruptedByStreamFailure) {
                trackId = null
            }
            if (!interruptedByStreamFailure) {
                positionMs = durationMs
            }

            if (prevId != null) {
                if (interruptedByStreamFailure) {
                    LocalStreamProxy.invalidateSession(prevId)
                    advanceAfterTrackEnd(prevId, 0L, finished = false)
                } else if (isNaturalCompletion) {
                    val allowCompleteSave = !isRecordOnlyListened() || listenTracker.hasReachedSaveThreshold(prevId)
                    if (allowCompleteSave && LocalStreamProxy.isRunning()) {
                        LocalStreamProxy.onTrackCompleted(prevId, if (isCurrentTrackHQ) "2" else "1")
                    }
                    // Если трек физически завершился (EOF) до автоперехода — играем следующий сразу на 100% громкости.
                    val naturalCrossfadeMs = if (wasAutoTriggered) {
                        (crossfadeSeconds * 1000L).takeIf { it > 0L } ?: 0L
                    } else {
                        0L
                    }
                    advanceAfterTrackEnd(prevId, naturalCrossfadeMs)
                } else {
                    if (upNextQueue.state.current?.inserted == true) {
                        onError("Не удалось воспроизвести трек очереди: $prevTitle")
                        skipFailedUpNext(prevId)
                        return@launch
                    }
                    println("⚠️ Трек упал или не смог запуститься.")
                    if (prevId.startsWith("local:")) {
                        onError("Ошибка: не удалось воспроизвести локальный файл.")
                        playNextTrack(prevId, source = TrackPlaySource.PLAY, crossfadeMs = 0L)
                    } else if (isCurrentTrackHQ) {
                        println("♻️ Fallback: Пытаемся скачать и воспроизвести LQ версию...")
                        isCurrentTrackHQ = false
                        playTrackForceLQ(prevId, prevTitle, prevArtist, source = TrackPlaySource.PLAY)
                    } else {
                        onError("Ошибка: не удалось воспроизвести трек даже в LQ.")
                        advanceAfterTrackEnd(prevId, 0L, finished = false)
                    }
                }
            }
        }
    }

    fun playNextTrack(
        currentId: String? = trackId,
        source: TrackPlaySource = TrackPlaySource.NEXT,
        crossfadeMs: Long = 0L,
        isAutoAdvance: Boolean = false,
    ) {
        val effectiveId = currentId ?: trackId
        AppLogger.d("PlaybackManager", "playNextTrack(source=$source, currentId=$effectiveId, auto=$isAutoAdvance)")
        lastPrevClickTimestamp = 0L
        if (source == TrackPlaySource.NEXT) setLoadingFor(source)
        playNextTarget(navigator.resolveNext(effectiveId), source, crossfadeMs, isAutoAdvance, effectiveId)
    }

    internal fun planSwipe(previous: Boolean): PlayerSwipePlan? {
        val current = trackId ?: return null
        val target = if (previous) navigator.planPrevious(current) else navigator.planNext(current)
        if (target == NavigationTarget.None) return null
        if (previous) {
            val track = target.preview ?: return null
            if (PlaybackQueueManager.isSameTrack(track, current)) return null
        }
        return PlayerSwipePlan(current, previous, target)
    }

    internal fun commitSwipe(plan: PlayerSwipePlan): Boolean {
        if (trackId != plan.currentId) return false
        val currentPlan = planSwipe(plan.previous) ?: return false
        val target = when {
            currentPlan == plan -> plan.target
            // Фоновая догрузка Волны может обновить хвост очереди во время 180ms слайда — не откатываем свайп.
            plan.target is NavigationTarget.Wave && currentPlan.target is NavigationTarget.Wave -> currentPlan.target
            else -> return false
        }
        lastPrevClickTimestamp = 0L
        return try {
            if (plan.previous) {
                setLoadingFor(TrackPlaySource.PREV)
                playPreviousTarget(navigator.resolvePrevious(plan.currentId, target), TrackPlaySource.PREV)
            } else {
                setLoadingFor(TrackPlaySource.NEXT)
                playNextTarget(navigator.resolveNext(plan.currentId, target), TrackPlaySource.NEXT, 0L)
            }
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            resetLoadingFlags()
            onError("Не удалось переключить трек")
            AppLogger.e("PlaybackManager", "Ошибка переключения трека жестом", error)
            false
        }
    }

    internal suspend fun findSwipeCoverFile(track: FullTrackInfo): String? = withContext(DispatcherIO) {
        try {
            localTrackResolver.findLocalTrackFile(track.id, track.artists.joinToString { it.name }, track.title)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLogger.e("PlaybackManager", "Ошибка поиска обложки", error)
            null
        }
    }

    private fun playNextTarget(
        target: NavigationTarget,
        source: TrackPlaySource,
        crossfadeMs: Long,
        isAutoAdvance: Boolean = false,
        lastTrackId: String? = trackId,
    ) {
        when (target) {
            is NavigationTarget.UpNext -> playUpNextTrack(target.preview, source, crossfadeMs)
            is NavigationTarget.Wave -> waveBridge?.playNextWaveTrack(crossfadeMs, source)
            is NavigationTarget.Track -> playNavigationTrack(target, source, crossfadeMs)
            is NavigationTarget.LoadMoreAfter -> loadMoreAndPlayNext(target.currentIndex, source, crossfadeMs, isAutoAdvance, lastTrackId)
            NavigationTarget.WaveFallback -> waveBridge?.playNextWaveTrack(source = source)
            NavigationTarget.None -> if (isAutoAdvance) stopAtEndOfQueue(lastTrackId) else isNextLoading = false
        }
    }

    private fun loadMoreAndPlayNext(
        currentIndex: Int,
        source: TrackPlaySource,
        crossfadeMs: Long,
        isAutoAdvance: Boolean,
        lastTrackId: String?,
    ) {
        if (source == TrackPlaySource.NEXT) isNextLoading = true
        scope.launch {
            try {
                val loaded = queueSource.loadMoreTracks()
                val updatedTracks = queueSource.getLoadedTracks()
                if (loaded && currentIndex + 1 < updatedTracks.size) {
                    playNavigationTrack(updatedTracks[currentIndex + 1], source, crossfadeMs)
                    return@launch
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("PlaybackManager: Ошибка догрузки следующей страницы: ${e.message}")
                if (source == TrackPlaySource.NEXT) isNextLoading = false
            }
            if (queueManager.repeatMode == PlaybackRepeatMode.OFF) {
                if (isAutoAdvance) {
                    stopAtEndOfQueue(lastTrackId)
                } else if (source == TrackPlaySource.NEXT) {
                    isNextLoading = false
                }
                return@launch
            }
            val firstTrack = queueSource.getLoadedTracks().firstOrNull { !isUnavailableLikedTrackId(it.id) }
            if (firstTrack != null) {
                playNavigationTrack(firstTrack, source, crossfadeMs)
            } else if (isAutoAdvance) {
                stopAtEndOfQueue(lastTrackId)
            } else if (source == TrackPlaySource.NEXT) {
                isNextLoading = false
            }
        }
    }

    private fun playNavigationTrack(track: FullTrackInfo, source: TrackPlaySource, crossfadeMs: Long) =
        playNavigationTrack(NavigationTarget.Track(track, track.albums.firstOrNull()?.id), source, crossfadeMs)

    private fun playNavigationTrack(target: NavigationTarget.Track, source: TrackPlaySource, crossfadeMs: Long = 0L) {
        playTrack(
            targetTrackId = target.preview.id,
            targetTrackTitle = target.preview.title,
            targetArtistName = target.preview.artists.joinToString { it.name },
            targetAlbumId = target.albumId,
            targetCoverUri = target.preview.coverUri,
            isManualSelection = false,
            source = source,
            crossfadeMs = crossfadeMs,
        )
    }

    fun playPrevTrack(currentId: String? = trackId, source: TrackPlaySource = TrackPlaySource.PREV) {
        try {
            val now = currentTimeMillis()
            val currentPos = if (positionMs > 0L) positionMs else audioPlayer.getCurrentPositionMs()
            val timeSinceLastPrev = now - lastPrevClickTimestamp
            AppLogger.d("PlaybackManager", "playPrevTrack(source=$source, pos=$currentPos, isPlaying=$isPlaying, isPaused=$isPaused)")

            if (trackId != null && currentPos > PREV_RESTART_THRESHOLD_MS && timeSinceLastPrev > PREV_DOUBLE_CLICK_WINDOW_MS) {
                println("PlaybackManager: ⏮ Трек играет $currentPos мс (> 5 сек) -> перезапуск с начала")
                lastPrevClickTimestamp = now
                seekTo(0L)
                return
            }

            lastPrevClickTimestamp = 0L

            if (source == TrackPlaySource.PREV) setLoadingFor(source)
            playPreviousTarget(navigator.resolvePrevious(currentId ?: trackId), source)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.e("PlaybackManager", "Ошибка playPrevTrack: ${t.message}", t)
            isPrevLoading = false
        }
    }

    private fun playPreviousTarget(target: NavigationTarget, source: TrackPlaySource) {
        when (target) {
            is NavigationTarget.UpNext -> playUpNextTrack(target.preview, source)
            is NavigationTarget.Wave, NavigationTarget.WaveFallback -> waveBridge?.playPrevWaveTrack()
            is NavigationTarget.Track -> playNavigationTrack(target, source)
            is NavigationTarget.LoadMoreAfter -> isPrevLoading = false
            NavigationTarget.None -> {
                isPrevLoading = false
                if (!upNextQueue.state.started && queueManager.repeatMode == PlaybackRepeatMode.OFF && trackId != null) {
                    seekTo(0L)
                }
            }
        }
    }

    fun calculateNextTrackCandidate(): FullTrackInfo? {
        val target = navigator.planNext(trackId)
        if (target !is NavigationTarget.UpNext && !isPlayingUpNextTrack) {
            upNextQueue.captureShuffleCycle(queueManager.playedInCycleTrackIds)
        }
        return target.preview
    }

    internal fun isNextTrackLocal(): Boolean =
        preloader.isLocallyAvailable(queueManager.plannedNextTrack, allowDiskLookup = currentPlayingFilePath != null)

    internal fun isNextTrackPreloaded(): Boolean = preloader.isPreloaded(queueManager.plannedNextTrack?.id)

    fun schedulePreload() = preloader.schedule(plannedNextTrack)

    private fun planNextAndPreload() {
        queueManager.plannedNextTrack = calculateNextTrackCandidate()
        schedulePreload()
    }

    private fun startProxyStream(
        streamTrackId: String,
        fallbackDurationTrackId: String?,
        resolvedAlbumId: Long?,
        cleanTitle: String,
        cleanArtist: String,
        quality: String,
        crossfadeMs: Long,
        resolvedCoverUri: String?,
        isWave: Boolean,
        source: TrackPlaySource,
        deferPreloadUntilStarted: Boolean,
        onPlayerStarted: () -> Unit,
    ) {
        val knownDuration = if (fallbackDurationTrackId != null) {
            resolveKnownDurationMs(streamTrackId, fallbackDurationTrackId)
        } else {
            resolveKnownDurationMs(streamTrackId)
        }
        noteTrackDurationTransition(nextTrackId = streamTrackId, knownDuration = knownDuration)
        trackId = streamTrackId
        albumId = resolvedAlbumId
        trackTitle = cleanTitle
        artistName = cleanArtist
        positionMs = 0L
        bitrate = DownloadedAudioWriter.defaultBitrate(quality)
        isCurrentTrackHQ = (quality == "2")
        isCurrentStreamOverridden = false
        isCurrentStreamRemoteFallback = false
        currentPlayingFilePath = null
        currentPlayingSizeBytes = null
        loudnessController.cachedStreamInfo(streamTrackId)?.let { cachedMeta ->
            applyResolvedStreamInfo(cachedMeta, knownDuration)
        }
        if (errorRecovery.lastStreamWarningTrackId == streamTrackId) {
            LocalStreamProxy.invalidateSession(streamTrackId)
        }
        val streamUrl = LocalStreamProxy.getStreamUrl(
            trackId = streamTrackId,
            quality = quality,
            title = cleanTitle,
            artist = cleanArtist,
        )
        println("⚡ [Стриминг] Запуск потока через LocalStreamProxy: $streamUrl")
        // Не вызываем finalizePlaybackStart, если playFromUrl синхронно вернул ошибку и запустил восстановление.
        val errorSeqBeforePlay = playbackErrorSequence
        loudnessController.startPlayerWithNormalization(streamTrackId, crossfadeMs) {
            onPlayerStarted()
            audioPlayer.playFromUrl(streamUrl, crossfadeMs)
        }
        if (playbackErrorSequence != errorSeqBeforePlay) {
            return
        }
        finalizePlaybackStart(
            startedTrackId = streamTrackId,
            cleanTitle = cleanTitle,
            cleanArtist = cleanArtist,
            resolvedCoverUri = resolvedCoverUri,
            updateMediaControls = true,
            notifyTrackStarted = {
                onTrackStarted?.invoke(streamTrackId, cleanTitle, cleanArtist, resolvedCoverUri, isWave, source)
            },
            preloadNext = false,
        )
        preloader.clearAudio()
        if (deferPreloadUntilStarted) {
            // Defer next-stream preload until onPlaybackStarted confirms playback so retries do not double external requests.
            queueManager.plannedNextTrack = calculateNextTrackCandidate()
            CoverImageLoader.prefetch(queueManager.plannedNextTrack?.let { resolveTrackCoverUri(it.coverUri, it.id) })
        } else {
            planNextAndPreload()
        }
    }

    private suspend fun saveAndPlayDownloadedAudio(
        audioData: DownloadedTrackAudio,
        forTrackId: String,
        cleanTitle: String,
        cleanArtist: String,
        quality: String,
        crossfadeMs: Long,
        canSaveToDisk: Boolean,
        invalidateLocalCache: Boolean,
        resolveSavedFile: Boolean,
        onPlayerStarted: () -> Unit,
    ) {
        if (isRecordToDisk() && !isRecordOnlyListened() && canSaveToDisk) {
            val savedPath = audioWriter.save(forTrackId, cleanTitle, cleanArtist, quality, audioData, coverUri)
            if (invalidateLocalCache) {
                localTrackResolver.invalidateCache()
            }
            onTrackSavedToDisk?.invoke()
            val resolvedFile = if (resolveSavedFile) {
                localTrackResolver.findLocalTrackFile(
                    trackId = forTrackId,
                    artist = cleanArtist,
                    title = cleanTitle,
                    selectedQuality = quality,
                ) ?: savedPath
            } else {
                savedPath
            }
            currentPlayingFilePath = resolvedFile
            trackLoudnessStore?.recordSavedTrack(
                filePath = resolvedFile,
                artist = cleanArtist,
                title = cleanTitle,
                loudnessDb = audioData.loudnessDb ?: loudnessController.cachedLoudnessDb(forTrackId),
                r128 = findTrackInfo(forTrackId)?.r128,
            )
            loudnessController.startPlayerWithNormalization(forTrackId, crossfadeMs, audioData.loudnessDb) {
                onPlayerStarted()
                audioPlayer.playFromFile(resolvedFile, crossfadeMs)
            }
        } else {
            currentPlayingFilePath = null
            loudnessController.startPlayerWithNormalization(forTrackId, crossfadeMs, audioData.loudnessDb) {
                onPlayerStarted()
                audioPlayer.playFromBytes(audioData.result, crossfadeMs)
            }
        }
    }

    private fun finalizePlaybackStart(
        startedTrackId: String,
        cleanTitle: String,
        cleanArtist: String,
        resolvedCoverUri: String?,
        updateMediaControls: Boolean,
        notifyTrackStarted: (() -> Unit)?,
        preloadNext: Boolean,
    ) {
        isPlaying = true
        isPaused = false
        resetLoadingFlags()
        releasePlaybackWakeLock()
        if (updateMediaControls) {
            systemMediaControls.updateMetadata(
                cleanTitle,
                cleanArtist,
                "",
                durationMs,
                startedTrackId,
                resolvedCoverUri,
                isLiked = isTrackLiked?.invoke(startedTrackId) == true,
            )
            systemMediaControls.updatePlaybackState(true, false, 0L)
        }
        notifyTrackStarted?.invoke()
        progressMonitor.start()
        if (preloadNext) {
            planNextAndPreload()
        }
    }

    private fun applyDownloadedAudioInfo(audio: DownloadedTrackAudio, forTrackId: String, quality: String) {
        positionMs = 0L
        durationMs = resolveKnownDurationMs(forTrackId)
        currentPlayingSizeBytes = audio.result.size.toLong()
        bitrate = DownloadedAudioWriter.resolveBitrate(audio, durationMs) ?: DownloadedAudioWriter.defaultBitrate(quality)
        isCurrentTrackHQ = (quality == "2")
        isCurrentStreamOverridden = audio.isExternalOverride
        isCurrentStreamRemoteFallback = audio.isRemoteAudioFallback
        recordResolvedRemoteFallback(forTrackId, audio.isRemoteAudioFallback)
    }

    internal fun effectiveCrossfadeMs(totalDurationMs: Long): Long {
        val crossfadeMs = crossfadeSeconds * 1000L
        return if (crossfadeMs > 0L) minOf(crossfadeMs, (totalDurationMs * 0.35f).toLong()) else 0L
    }

    fun onQueueUpdated() {
        val candidate = calculateNextTrackCandidate()
        if (candidate?.id != plannedNextTrack?.id) {
            plannedNextTrack = candidate
            if (isPlaying && (currentPlayingFilePath != null || listenTracker.activeTrackId == trackId)) {
                schedulePreload()
            }
        }
    }

    fun release() {
        preloader.reset()
        plannedNextTrack = null
        playTrackJob?.cancel()
        errorHandlingJob?.cancel()
        progressMonitor.cancel()
        audioPlayer.release()
        systemMediaControls.release()
        LocalStreamProxy.stop()
    }
}
