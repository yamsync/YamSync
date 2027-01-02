package io.github.audiz.wave

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import io.github.audiz.DispatcherIO
import io.github.audiz.TrackPlaySource
import io.github.audiz.api.MusicRepository
import io.github.audiz.api.currentIsoUtcTimestamp
import io.github.audiz.api.generatePlayUuid
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LastPlaybackSession
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.models.WaveThemeCategory
import io.github.audiz.models.WaveThemeOption
import io.github.audiz.player.PlaybackEndReason
import io.github.audiz.player.PlaybackManager
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.player.WavePlaybackBridge
import io.github.audiz.releasePlaybackWakeLock
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.microai.WaveSwitchbackController
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import io.github.audiz.wave.telemetry.WaveTelemetryQueueStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class WaveManager(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    private val getAccessToken: () -> String,
    private val onTrackLiked: ((String) -> Unit)? = null,
    private val onError: ((String) -> Unit)? = null,
    private val restoreTrackDetails: suspend (String) -> FullTrackInfo? = { id ->
        if (getAccessToken().isBlank()) null
        else repository.getTracksDetails(listOf(id)).result.firstOrNull { it.id == id }
    },
    private val shouldSkipRecommendedTrack: ((FullTrackInfo) -> Boolean)? = null,
    private val isRecentRepeat: (FullTrackInfo) -> Boolean = { false },
    private val awaitRecentHistory: suspend () -> Unit = {},
    private val getMusicStoragePath: () -> String = { "" },
    private val ourWaveEngineProvider: (() -> OurWaveEngine)? = null,
    private val onStationArtistsLoaded: ((List<String>) -> Unit)? = null,
    private val onWaveAnchorSkip: ((anchorArtists: List<String>, skippedArtist: String) -> Unit)? = null,
    private val onWaveAnchorPositive: ((anchorTracks: List<FullTrackInfo>, targetTrack: FullTrackInfo, liked: Boolean) -> Unit)? = null,
    private val onResetYouTubeAvailability: (() -> Unit)? = null,
) : WavePlaybackBridge {
    private val ourWaveEngine: OurWaveEngine? by lazy { ourWaveEngineProvider?.invoke() }
    private var playbackManager: PlaybackManager? = null
    private val presetHistoryStore = WavePresetHistoryStore()

    private val catalogStore = WaveCatalogStore(
        scope = scope,
        repository = repository,
        getAccessToken = getAccessToken,
        getMusicStoragePath = getMusicStoragePath,
    )

    private lateinit var ourWaveBatchController: OurWaveBatchController

    private val feedbackCoordinator = OurWaveFeedbackCoordinator(
        onWaveAnchorSkip = onWaveAnchorSkip,
        onWaveAnchorPositive = onWaveAnchorPositive,
        getCurrentWaveSeeds = { currentWaveSeeds },
        getEffectiveWaveSource = { effectiveWaveSource },
        getCurrentWaveTrack = { currentWaveTrack },
        getOurWaveAnchorTrack = { ourWaveBatchController.anchorTrack },
        getTrackPlayId = { trackPlayIds[it] },
        isOurWaveActiveNow = { isWaveMode && isOurWaveActive },
        onDropOriginSeedFromTail = { ourWaveBatchController.dropOriginSeedFromTail(it) },
        onPruneRejectedTracksFromTail = { ourWaveBatchController.pruneRejectedTracksFromTail(it) },
        onPruneSimilarTracksFromTail = { slot, key, trackId ->
            ourWaveBatchController.pruneSimilarTracksFromTail(slot, key, trackId)
        },
        onBoostSimilarTracksInTail = { ourWaveBatchController.boostSimilarTracksInTail(it) },
        onRebuildTail = { trigger, current, reason ->
            ourWaveBatchController.rebuildTail(trigger, current, reason)
        },
    )

    private val sessionHost: WaveSessionHost = object : WaveSessionHost {
        override val isWaveMode: Boolean get() = this@WaveManager.isWaveMode
        override val isWaveLoading: Boolean get() = this@WaveManager.isWaveLoading
        override val currentWaveSeeds: List<String> get() = this@WaveManager.currentWaveSeeds
        override val currentWaveTitle: String? get() = this@WaveManager.currentWaveTitle
        override val currentWaveTrack: FullTrackInfo? get() = this@WaveManager.currentWaveTrack
        override val effectiveWaveSource: WaveEngineSource? get() = this@WaveManager.effectiveWaveSource
        override val waveTracks: SnapshotStateList<FullTrackInfo> get() = this@WaveManager.waveTracks
        override val wavePastTracks: SnapshotStateList<FullTrackInfo> get() = this@WaveManager.wavePastTracks
        override val waveFutureTracks: SnapshotStateList<FullTrackInfo> get() = this@WaveManager.waveFutureTracks
        override val waveCurrentIndex: Int get() = this@WaveManager.waveCurrentIndex
        override val hasPendingAutoAdvance: Boolean get() = pendingAutoAdvanceSource != null
        override val isReplenishmentActive: Boolean get() = replenishmentJob?.isActive == true
        override val isOurWaveActive: Boolean get() = this@WaveManager.isOurWaveActive

        override fun setWaveLoading(loading: Boolean) {
            this@WaveManager.isWaveLoading = loading
        }

        override fun setWaveModeAndIndex(mode: Boolean, index: Int) {
            this@WaveManager.waveCurrentIndex = index
            this@WaveManager.isWaveMode = mode
        }

        override fun setWaveHeader(title: String?, seeds: List<String>) {
            this@WaveManager.currentWaveTitle = title
            this@WaveManager.currentWaveSeeds = seeds
        }

        override fun setEffectiveWaveSource(source: WaveEngineSource?) {
            this@WaveManager.effectiveWaveSource = source
        }

        override fun replaceReplenishmentJob(block: suspend CoroutineScope.() -> Unit) {
            replenishmentJob?.cancel()
            replenishmentJob = scope.launch(block = block)
        }

        override fun cancelReplenishmentJob() {
            replenishmentJob?.cancel()
        }

        override fun setLoadingFor(source: TrackPlaySource) {
            playbackManager?.setLoadingFor(source)
        }

        override fun setLoadingPlayFlag() {
            playbackManager?.setLoadingFlags(next = false, prev = false, play = true)
        }

        override fun resetLoadingFlags() {
            playbackManager?.resetLoadingFlags()
        }

        override fun clearPendingAdvance() {
            pendingAutoAdvanceSource = null
            pendingAutoAdvanceCrossfadeMs = 0L
        }

        override fun clearPendingAdvanceAndResetLoading() {
            this@WaveManager.clearPendingAdvanceAndResetLoading()
        }

        override fun consumePendingAdvance(): Pair<TrackPlaySource, Long>? =
            this@WaveManager.consumePendingAdvance()

        override fun queuePendingAdvance(source: TrackPlaySource, crossfadeMs: Long) {
            this@WaveManager.queuePendingAdvance(source, crossfadeMs)
        }

        override fun clearTrackSessionState() {
            this@WaveManager.clearTrackSessionState()
        }

        override fun clearWaveFutureTracks() {
            this@WaveManager.waveFutureTracks.clear()
        }

        override fun clearRotorSessionState() {
            rotorController.clearSessionState(clearIds = true)
        }

        override fun installInitialTracks(tracks: List<FullTrackInfo>, restoredTrack: FullTrackInfo?) {
            this@WaveManager.installInitialTracks(tracks, restoredTrack)
        }

        override fun finishInitialBatchPlayback(autoPlay: Boolean, source: TrackPlaySource, restoredTrack: FullTrackInfo?) {
            this@WaveManager.finishInitialBatchPlayback(autoPlay, source, restoredTrack)
        }

        override fun playFirstRecommendation(source: TrackPlaySource, crossfadeMs: Long) {
            this@WaveManager.playFirstRecommendation(source, crossfadeMs)
        }

        override fun recommendedIndex(start: Int, currentId: String?): Int? =
            this@WaveManager.recommendedIndex(start, currentId)

        override fun recordThematicWave(title: String?, seeds: List<String>) {
            this@WaveManager.recordThematicWave(title, seeds)
        }

        override fun onQueueUpdated() {
            playbackManager?.onQueueUpdated()
        }

        override fun onError(message: String) {
            this@WaveManager.onError?.invoke(message)
        }

        override fun onTrackLiked(trackId: String) {
            this@WaveManager.onTrackLiked?.invoke(trackId)
        }

        override fun onStationArtistsLoaded(artists: List<String>) {
            this@WaveManager.onStationArtistsLoaded?.invoke(artists)
        }

        override fun onRestartCurrentWave(autoPlay: Boolean, source: TrackPlaySource) {
            if (currentWaveSeeds.isNotEmpty()) {
                startThematicWave(currentWaveTitle, currentWaveSeeds, autoPlay = autoPlay, source = source)
            } else {
                loadInitialWave(autoPlay = autoPlay, source = source)
            }
        }

        override fun getTrackStartTimestamp(trackId: String): String? = trackStartTimestamps[trackId]
        override fun getTrackPlayId(trackId: String): String? = trackPlayIds[trackId]
        override fun getPlaybackPositionMs(): Long = playbackManager?.positionMs ?: 0L
        override fun getPlaybackDurationMs(): Long = playbackManager?.durationMs ?: 0L
    }

    private val rotorController: YandexRotorWaveController = YandexRotorWaveController(
        scope = scope,
        repository = repository,
        isRecentRepeat = isRecentRepeat,
        awaitRecentHistory = awaitRecentHistory,
        host = sessionHost,
    )

    internal val sessionRepulsionRing: SessionRepulsionRing
        get() = feedbackCoordinator.sessionRepulsionRing

    internal fun attachOurWaveTraceLogger(logger: OurWaveTraceLogger) {
        feedbackCoordinator.updateDeps { copy(traceLogger = logger) }
    }

    internal fun attachTelemetryQueue(
        queueStore: WaveTelemetryQueueStore,
        getAudioFeatures: (FullTrackInfo) -> TrackAudioFeatures? = { null },
    ) {
        feedbackCoordinator.updateDeps {
            copy(
                telemetryQueueStore = queueStore,
                getTrackAudioFeatures = getAudioFeatures,
            )
        }
    }

    internal fun attachMicroAi(
        tasteModelStore: TasteModelStore,
        getArtistVectorMap: () -> ArtistVectorMap?,
        getLikedTracksVersion: () -> Long = { -1L },
        getLikedTracks: () -> List<LikedTrackEntry>,
        getCollectionVersion: () -> Long = { 0L },
        getCollectionSignals: () -> UserCollectionTasteBundle = { UserCollectionTasteBundle.EMPTY },
        getHiddenArtistsVersion: () -> Long = { -1L },
        getHiddenArtists: () -> Set<String>,
        getSimilarityGraph: () -> ArtistSimilarityGraph,
        isTrackLiked: (FullTrackInfo) -> Boolean = { true },
        switchbackController: WaveSwitchbackController? = null,
    ) {
        feedbackCoordinator.updateDeps {
            copy(
                tasteModelStore = tasteModelStore,
                getArtistVectorMap = getArtistVectorMap,
                getLikedTracksVersion = getLikedTracksVersion,
                getLikedTracksSnapshot = getLikedTracks,
                getCollectionVersion = getCollectionVersion,
                getCollectionSignalsSnapshot = getCollectionSignals,
                getHiddenArtistsVersion = getHiddenArtistsVersion,
                getHiddenArtistsSnapshot = getHiddenArtists,
                getSimilarityGraphSnapshot = getSimilarityGraph,
                isTrackCurrentlyLiked = isTrackLiked,
                experimentController = switchbackController,
            )
        }
    }

    internal fun attachRemoteWaveCoordinator(coordinator: RemoteWaveCoordinator) {
        feedbackCoordinator.updateDeps { copy(remoteWaveCoordinator = coordinator) }
    }

    fun attachPlayback(playback: PlaybackManager) {
        this.playbackManager = playback
    }

    val ynisonWaveSessionId: String? get() = rotorController.ynisonWaveSessionId
    val isFetchingYnison: Boolean get() = rotorController.isFetchingYnison
    val ynisonHost: String? get() = rotorController.ynisonHost
    val ynisonError: String? get() = rotorController.ynisonError

    val waveRadioSessionId: String? get() = rotorController.waveRadioSessionId
    val waveBatchId: String? get() = rotorController.waveBatchId

    override val waveTracks: SnapshotStateList<FullTrackInfo> = mutableStateListOf()
    override var waveCurrentIndex by mutableStateOf(0)
        private set
    override var isWaveMode by mutableStateOf(false)
        private set
    var isWaveLoading by mutableStateOf(false)
        private set

    var currentWaveTitle by mutableStateOf<String?>(null)
        private set
    var currentWaveSeeds by mutableStateOf<List<String>>(emptyList())
        private set
    var effectiveWaveSource by mutableStateOf<WaveEngineSource?>(null)
        private set
    val activeWaveSource: WaveEngineSource
        get() = effectiveWaveSource ?: resolveWaveEngineSource(currentWaveSeeds)

    companion object {
        private const val MAX_WAVE_PAST_TRACKS = 20
        private const val OUR_WAVE_REPLENISH_THRESHOLD = 3
        private const val ROTOR_REPLENISH_THRESHOLD = 4
        val ALL_STYLE_PRESETS: List<ThematicWavePreset> = WavePresetHistoryStore.ALL_STYLE_PRESETS
        val LOCAL_FALLBACK_CATEGORIES: List<WaveThemeCategory> = WavePresetHistoryStore.LOCAL_FALLBACK_CATEGORIES
    }

    private fun replenishThreshold(): Int =
        if (isOurWaveActive) OUR_WAVE_REPLENISH_THRESHOLD else ROTOR_REPLENISH_THRESHOLD

    val personalWaveStations: SnapshotStateList<WaveThemeOption>
        get() = catalogStore.personalWaveStations
    val waveCategories: SnapshotStateList<WaveThemeCategory>
        get() = catalogStore.waveCategories
    val isWaveCatalogLoading: Boolean
        get() = catalogStore.isWaveCatalogLoading

    fun loadWaveCatalog(forceRefresh: Boolean = false) {
        catalogStore.loadCatalog(forceRefresh)
    }

    fun buildQuickWaveChips(
        artistWaves: List<WaveThemeOption> = emptyList(),
        limit: Int = 4,
        includeOnlineOurWave: Boolean = true,
    ): List<ThematicWavePreset> = presetHistoryStore.buildQuickWaveChips(
        recentThematicWaves = recentThematicWaves,
        personalWaveStations = personalWaveStations,
        waveCategories = waveCategories,
        defaultThematicWaves = defaultThematicWaves,
        artistWaves = artistWaves,
        limit = limit,
        includeOnlineOurWave = includeOnlineOurWave,
    )

    val defaultThematicWaves: SnapshotStateList<ThematicWavePreset> = mutableStateListOf()

    fun refreshDefaultThematicWaves() {
        val selected = presetHistoryStore.selectDefaultThematicWaves(recentThematicWaves)
        defaultThematicWaves.clear()
        defaultThematicWaves.addAll(selected)
    }

    val recentThematicWaves: SnapshotStateList<ThematicWavePreset> = mutableStateListOf()

    fun loadSavedWaveStyle(): ThematicWavePreset? = presetHistoryStore.loadSavedWaveStyle()

    fun restoreWaveHeader(title: String?, seeds: List<String>) {
        if (seeds.isEmpty()) return
        currentWaveTitle = title?.takeIf { it.isNotBlank() }
        currentWaveSeeds = seeds
        effectiveWaveSource = null
    }

    fun restoreWaveStyleFromConfig(): ThematicWavePreset? {
        val saved = loadSavedWaveStyle()
        if (saved != null && saved.seeds.isNotEmpty()) {
            restoreWaveHeader(saved.title, saved.seeds)
            isWaveMode = true
            return saved
        }
        return null
    }

    fun refreshYnisonSession() {
        if (getAccessToken().isBlank()) return
        rotorController.refreshYnisonSession()
    }

    init {
        ourWaveBatchController = OurWaveBatchController(
            engineProvider = { ourWaveEngine },
            feedbackCoordinator = feedbackCoordinator,
            presetHistoryStore = presetHistoryStore,
            onResetYouTubeAvailability = onResetYouTubeAvailability,
            host = sessionHost,
        )
        loadRecentThematicWaves()
        refreshDefaultThematicWaves()
    }

    private fun loadRecentThematicWaves() {
        val list = presetHistoryStore.loadRecentThematicWaves()
        if (list.isNotEmpty()) {
            recentThematicWaves.clear()
            recentThematicWaves.addAll(list)
        }
    }

    private fun recordThematicWave(title: String?, seeds: List<String>) {
        if (seeds.isEmpty()) return
        val displayTitle = title?.takeIf { it.isNotBlank() } ?: "Моя Волна"
        val updated = presetHistoryStore.recordThematicWave(displayTitle, seeds, recentThematicWaves)
        recentThematicWaves.clear()
        recentThematicWaves.addAll(updated)
        if (defaultThematicWaves.any { it.title.equals(displayTitle, ignoreCase = true) || it.seeds == seeds }) {
            refreshDefaultThematicWaves()
        }
    }

    var activeWaveTrack by mutableStateOf<FullTrackInfo?>(null)
        private set

    val currentWaveTrack: FullTrackInfo?
        get() = activeWaveTrack ?: waveTracks.getOrNull(waveCurrentIndex)

    override fun isRecentWaveRepeat(track: FullTrackInfo): Boolean = isRecentRepeat(track)

    private fun recommendedIndex(start: Int, currentId: String? = null): Int? =
        WaveQueueTailMaintenance.findRecommendedNextIndex(
            tracks = waveTracks,
            start = start,
            currentId = currentId,
            isRecentRepeat = isRecentRepeat,
            shouldSkipTrack = shouldSkipRecommendedTrack,
        )

    override fun getNextWaveTrackCandidate(): FullTrackInfo? {
        val currentId = currentWaveTrack?.id
        return getForwardWaveTrackCandidate() ?: recommendedIndex(waveCurrentIndex + 1, currentId)?.let(waveTracks::get)
    }

    override fun getForwardWaveTrackCandidate(): FullTrackInfo? =
        waveFutureTracks.firstOrNull { it.id != currentWaveTrack?.id }

    override fun getPreviousWaveTrackCandidate(): FullTrackInfo? = wavePastTracks.lastOrNull()

    override fun getWavePlaybackHistory(): List<FullTrackInfo> = wavePastTracks.toList()

    val wavePastTracks: SnapshotStateList<FullTrackInfo> = mutableStateListOf()
    val waveFutureTracks: SnapshotStateList<FullTrackInfo> = mutableStateListOf()

    private val trackStartTimestamps = mutableMapOf<String, String>()
    private val trackPlayIds = mutableMapOf<String, String>()
    private var replenishmentJob: Job? = null
    private var pendingAutoAdvanceSource: TrackPlaySource? = null
    private var pendingAutoAdvanceCrossfadeMs: Long = 0L

    private fun recordPastTrack(track: FullTrackInfo) {
        if (wavePastTracks.lastOrNull()?.id == track.id) return
        wavePastTracks.add(track)
        if (wavePastTracks.size > MAX_WAVE_PAST_TRACKS) {
            wavePastTracks.removeAt(0)
        }
    }

    private fun clearTrackSessionState() {
        trackStartTimestamps.clear()
        trackPlayIds.clear()
        waveTracks.clear()
        wavePastTracks.clear()
        waveFutureTracks.clear()
    }

    private fun queuePendingAdvance(source: TrackPlaySource, crossfadeMs: Long) {
        pendingAutoAdvanceSource = source
        pendingAutoAdvanceCrossfadeMs = crossfadeMs
        playbackManager?.setLoadingFor(source)
    }

    private fun consumePendingAdvance(): Pair<TrackPlaySource, Long>? {
        val src = pendingAutoAdvanceSource ?: return null
        val cf = pendingAutoAdvanceCrossfadeMs
        pendingAutoAdvanceSource = null
        pendingAutoAdvanceCrossfadeMs = 0L
        return src to cf
    }

    private fun clearPendingAdvanceAndResetLoading() {
        if (pendingAutoAdvanceSource != null) {
            pendingAutoAdvanceSource = null
            pendingAutoAdvanceCrossfadeMs = 0L
            playbackManager?.resetLoadingFlags()
        }
    }

    private fun finishInitialBatchPlayback(
        autoPlay: Boolean,
        source: TrackPlaySource,
        restoredTrack: FullTrackInfo?,
    ) {
        val pending = consumePendingAdvance()
        if (pending != null) {
            val (pendingSource, pendingCrossfade) = pending
            if (restoredTrack != null && waveTracks.isNotEmpty()) {
                recordPastTrack(restoredTrack)
                val nextIdx = recommendedIndex(waveCurrentIndex + 1, restoredTrack.id) ?: recommendedIndex(0)
                if (nextIdx != null) {
                    playWaveTrack(nextIdx, pendingSource, pendingCrossfade)
                } else {
                    playbackManager?.resetLoadingFlags()
                }
            } else if (waveTracks.isNotEmpty()) {
                playFirstRecommendation(source = pendingSource, crossfadeMs = pendingCrossfade)
            } else {
                playbackManager?.resetLoadingFlags()
            }
            return
        }
        if (autoPlay && waveTracks.isNotEmpty()) {
            playFirstRecommendation(source = source)
        } else if (autoPlay) {
            playbackManager?.resetLoadingFlags()
        }
    }

    fun onNetworkOrProxyChanged(forceRebuildTail: Boolean = false) =
        ourWaveBatchController.onNetworkOrProxyChanged(forceRebuildTail)

    fun onRemoteWaveModeChanged(reason: String) = ourWaveBatchController.onRemoteWaveModeChanged(reason)

    fun onWaveDiversityModeChanged(reason: String) = ourWaveBatchController.onWaveDiversityModeChanged(reason)

    fun onMyWaveConfigChanged(config: MyWaveConfig) = ourWaveBatchController.onMyWaveConfigChanged(config)

    val isOurWaveActive: Boolean
        get() = OurWaveSeeds.isOurWaveSeeds(currentWaveSeeds)

    fun restoreSession(session: LastPlaybackSession): Job? {
        val track = session.lastTrackId?.takeIf { it.isNotBlank() }?.let { id ->
            session.lastTrackInfo?.takeIf { it.id == id } ?: FullTrackInfo(
                id = id,
                title = session.lastTrackTitle.orEmpty(),
                artists = listOf(FullArtistInfo(id = 0L, name = session.lastArtistName.orEmpty())),
                coverUri = session.lastCoverUri,
                durationMs = session.lastDurationMs,
                available = true
            )
        }
        if (track != null) {
            installInitialTracks(emptyList(), track)
            playbackManager?.setInitialTrack(track)
        }
        if (session.waveSeeds.isNotEmpty()) {
            startThematicWave(session.waveTitle, session.waveSeeds, autoPlay = false, restoredTrack = track)
        } else {
            initializeWave(autoPlay = false, source = TrackPlaySource.PLAY, restoredTrack = track, clearSavedStyle = false)
        }
        return if (track != null && track.durationMs <= 0L) scope.launch {
            try {
                val details = withContext(DispatcherIO) { restoreTrackDetails(track.id) } ?: return@launch
                if (details.id != track.id || !isWaveMode || currentWaveTrack?.id != track.id) return@launch
                val index = waveTracks.indexOfFirst { it.id == track.id }
                if (index >= 0) waveTracks[index] = details
                activeWaveTrack = details
                playbackManager?.refreshRestoredTrackMetadata(details)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("WaveManager", "Не удалось уточнить метаданные восстановленного трека: ${e.message}")
            }
        } else null
    }

    internal fun installInitialTracks(
        tracks: List<FullTrackInfo>,
        restoredTrack: FullTrackInfo? = null,
        seeds: List<String> = emptyList(),
    ) {
        if (seeds.isNotEmpty()) {
            currentWaveSeeds = seeds
            feedbackCoordinator.resetOnInstallInitialTracks(seeds)
        }
        val selected = restoredTrack?.let { saved ->
            tracks.firstOrNull { it.id == saved.id && it.durationMs > 0L }
                ?: currentWaveTrack?.takeIf { it.id == saved.id && it.durationMs > 0L }
                ?: saved
        }
        waveTracks.clear()
        if (selected != null) waveTracks.add(selected)
        waveTracks.addAll(tracks.filter { it.id != selected?.id }.distinctBy { it.id })
        waveCurrentIndex = 0
        activeWaveTrack = waveTracks.firstOrNull()
        isWaveMode = waveTracks.isNotEmpty()
        if (restoredTrack != null && selected != null) playbackManager?.refreshRestoredTrackMetadata(selected)
    }

    override fun loadInitialWave(autoPlay: Boolean, source: TrackPlaySource) {
        initializeWave(autoPlay, source)
    }

    private fun initializeWave(
        autoPlay: Boolean,
        source: TrackPlaySource,
        restoredTrack: FullTrackInfo? = null,
        clearSavedStyle: Boolean = true,
    ) {
        currentWaveTitle = null
        currentWaveSeeds = emptyList()
        effectiveWaveSource = null
        if (clearSavedStyle) {
            presetHistoryStore.clearSavedWaveStyle()
        }
        if (getAccessToken().isBlank()) {
            if (ourWaveEngine != null) {
                ourWaveBatchController.startBatch(
                    title = "Наша Волна",
                    seeds = listOf(OurWaveSeeds.PERSONAL),
                    autoPlay = autoPlay,
                    source = source,
                    restoredTrack = restoredTrack,
                )
            }
            return
        }
        rotorController.initializePersonalWave(
            autoPlay = autoPlay,
            source = source,
            restoredTrack = restoredTrack,
        )
    }

    fun startThematicWave(
        title: String?,
        seeds: List<String>,
        autoPlay: Boolean = true,
        source: TrackPlaySource = TrackPlaySource.PLAY,
        restoredTrack: FullTrackInfo? = null,
        anchorTrack: FullTrackInfo? = null,
    ) {
        if (seeds.isEmpty()) {
            initializeWave(autoPlay = autoPlay, source = source, restoredTrack = restoredTrack)
            return
        }

        if (OurWaveSeeds.isOurWaveSeeds(seeds)) {
            ourWaveBatchController.startBatch(
                title = title,
                seeds = seeds,
                autoPlay = autoPlay,
                source = source,
                restoredTrack = restoredTrack,
                anchorTrack = anchorTrack,
            )
            return
        }

        ourWaveBatchController.clearAnchor()
        currentWaveTitle = title
        currentWaveSeeds = seeds
        effectiveWaveSource = null
        recordThematicWave(title, seeds)
        presetHistoryStore.saveWaveStyle(title, seeds, logError = true)

        if (getAccessToken().isBlank()) {
            if (ourWaveEngine != null) {
                ourWaveBatchController.startBatch(
                    title = title ?: "Наша Волна",
                    seeds = listOf(OurWaveSeeds.PERSONAL),
                    autoPlay = autoPlay,
                    source = source,
                    restoredTrack = restoredTrack,
                )
            }
            return
        }

        rotorController.startThematicWave(
            title = title,
            seeds = seeds,
            autoPlay = autoPlay,
            source = source,
            restoredTrack = restoredTrack,
        )
    }

    fun startTasteSceneWave(
        scene: TasteSceneWave,
        seedTracks: List<FullTrackInfo>,
    ) {
        ourWaveBatchController.startBatch(
            title = scene.title,
            seeds = listOf(scene.seed),
            autoPlay = true,
            source = TrackPlaySource.PLAY,
            restoredTrack = null,
            anchorTrack = seedTracks.firstOrNull(),
            sceneAnchorTracks = seedTracks,
            sceneFamilyId = scene.familyId,
        )
    }

    internal fun shouldPreserveCurrentTailOverDegradedRecovery(
        currentTail: List<FullTrackInfo>,
        newTail: List<FullTrackInfo>,
    ): Boolean = ourWaveBatchController.shouldPreserveCurrentTailOverDegradedRecovery(currentTail, newTail)

    internal fun captureWaveTrackStartSnapshot(
        trackId: String,
        freshBeforePlay: Float?,
        artistWeightBeforePlay: Float?,
        isLikedBeforePlay: Boolean,
        isSoftLikedBeforePlay: Boolean,
    ) {
        if (!isWaveMode || !isOurWaveActive) return
        feedbackCoordinator.captureTrackStartSnapshot(
            trackId = trackId,
            currentTrack = currentWaveTrack,
            waveCurrentIndex = waveCurrentIndex,
            wavePastTracks = wavePastTracks,
            freshBeforePlay = freshBeforePlay,
            artistWeightBeforePlay = artistWeightBeforePlay,
            isLikedBeforePlay = isLikedBeforePlay,
            isSoftLikedBeforePlay = isSoftLikedBeforePlay,
        )
    }

    override fun onWaveTrackListenMilestone(trackId: String, listenedMs: Long, durationMs: Long) {
        if (!isWaveMode || !isOurWaveActive) return
        val current = currentWaveTrack ?: return
        if (!PlaybackQueueManager.isSameTrack(current, trackId)) return
        feedbackCoordinator.onTrackListenMilestone(
            current = current,
            listenedMs = listenedMs,
            durationMs = durationMs,
            interaction = playbackManager?.currentTrackInteractionSnapshot(),
        )
    }

    override fun onWaveTrackManualFocusMilestone(trackId: String, listenedMs: Long, durationMs: Long) {
        if (!isWaveMode || !isOurWaveActive) return
        val current = currentWaveTrack ?: return
        if (!PlaybackQueueManager.isSameTrack(current, trackId)) return
        feedbackCoordinator.onManualFocusMilestone(
            current = current,
            listenedMs = listenedMs,
            durationMs = durationMs,
            interaction = playbackManager?.currentTrackInteractionSnapshot(),
        )
    }

    fun canMarkTrackNotInMoodNow(track: FullTrackInfo): Boolean {
        if (!isWaveMode || !isOurWaveActive) return false
        val isPlayingWaveCurrent = playbackManager?.isPlayingUpNextTrack != true &&
            currentWaveTrack?.let { PlaybackQueueManager.isSameTrack(it, track.id) } == true
        if (isPlayingWaveCurrent) return true
        val start = (waveCurrentIndex + 1).coerceAtMost(waveTracks.size)
        for (i in start until waveTracks.size) {
            if (PlaybackQueueManager.isSameTrack(waveTracks[i], track.id)) return true
        }
        return false
    }

    fun markTrackNotInMoodNow(track: FullTrackInfo) {
        if (!canMarkTrackNotInMoodNow(track)) return
        val isStillCurrent = playbackManager?.isPlayingUpNextTrack != true &&
            currentWaveTrack?.let { PlaybackQueueManager.isSameTrack(it, track.id) } == true
        val action = feedbackCoordinator.processNotInMoodFeedback(
            track = track,
            isStillCurrent = isStillCurrent,
            interaction = playbackManager?.currentTrackInteractionSnapshot(),
        )
        if (!isStillCurrent) {
            val start = (waveCurrentIndex + 1).coerceAtMost(waveTracks.size)
            for (i in waveTracks.lastIndex downTo start) {
                if (PlaybackQueueManager.isSameTrack(waveTracks[i], track.id)) {
                    waveTracks.removeAt(i)
                }
            }
            waveFutureTracks.removeAll { PlaybackQueueManager.isSameTrack(it, track.id) }
            playbackManager?.onQueueUpdated()
            if (action.shouldRebuildTail) {
                ourWaveBatchController.rebuildTail(track, currentWaveTrack ?: track, action.reason ?: "не в настроение сейчас")
            }
            return
        }

        recordPastTrack(track)
        waveFutureTracks.clear()
        val nextIndex = recommendedIndex(waveCurrentIndex + 1, track.id)
        // Flush NOT_IN_MOOD before track switch so PlaybackManager does not emit a USER_SKIP penalty.
        playbackManager?.flushNotInMoodOutcome(track.id, stopAudio = nextIndex == null)
        if (nextIndex != null) {
            playWaveTrackInternal(nextIndex, TrackPlaySource.NEXT, 0L, triggerReplenish = false)
            val nextTrack = waveTracks[waveCurrentIndex]
            if (action.shouldRebuildTail) {
                ourWaveBatchController.rebuildTail(
                    triggerTrack = track,
                    currentPlayingTrack = nextTrack,
                    reason = action.reason ?: "не в настроение сейчас",
                )
            } else {
                val remainingAhead = waveTracks.size - (waveCurrentIndex + 1)
                if (remainingAhead <= replenishThreshold()) {
                    ourWaveBatchController.replenishAhead(track, nextTrack)
                }
            }
        } else {
            ourWaveBatchController.loadNextBatch(track, crossfadeMs = 0L, source = TrackPlaySource.NEXT)
        }
    }

    fun onOurWaveTrackLikeChanged(track: FullTrackInfo, liked: Boolean) {
        val isCurrent = currentWaveTrack?.let { PlaybackQueueManager.isSameTrack(it, track.id) } == true
        feedbackCoordinator.onTrackLikeChanged(
            track = track,
            liked = liked,
            isCurrent = isCurrent,
            interaction = playbackManager?.currentTrackInteractionSnapshot(),
        )
    }

    fun onOurWaveTrackLiked(track: FullTrackInfo) {
        onOurWaveTrackLikeChanged(track, liked = true)
    }

    fun markActiveTrackDisliked(trackId: String) {
        feedbackCoordinator.markActiveTrackDisliked(trackId)
    }

    fun onRecommendationHidden(track: FullTrackInfo, hiddenArtistName: String? = null) {
        if (!isWaveMode) return
        val normArtist = hiddenArtistName?.let(::normalizeTrackTastePart).orEmpty()
        val start = (waveCurrentIndex + 1).coerceAtMost(waveTracks.size)
        var removed = 0
        for (i in waveTracks.lastIndex downTo start) {
            val candidate = waveTracks[i]
            val sameTrack = PlaybackQueueManager.isSameTrack(candidate, track.id)
            val sameArtist = normArtist.isNotEmpty() && candidate.artists.flatMap { it.name.split(",") }.any {
                normalizeTrackTastePart(it) == normArtist
            }
            if (sameTrack || sameArtist) {
                waveTracks.removeAt(i)
                removed++
            }
        }
        val removedFuture = waveFutureTracks.removeAll { candidate ->
            val sameTrack = PlaybackQueueManager.isSameTrack(candidate, track.id)
            val sameArtist = normArtist.isNotEmpty() && candidate.artists.flatMap { it.name.split(",") }.any {
                normalizeTrackTastePart(it) == normArtist
            }
            sameTrack || sameArtist
        }
        if (removed > 0 || removedFuture) {
            playbackManager?.onQueueUpdated()
        }
        feedbackCoordinator.onRecommendationHiddenFeedback(
            track = track,
            hiddenArtistName = hiddenArtistName,
            normArtist = normArtist,
            isOurWaveActive = isOurWaveActive,
        )
    }

    fun resetToDefaultWave(autoPlay: Boolean = true) {
        currentWaveTitle = null
        currentWaveSeeds = emptyList()
        effectiveWaveSource = null
        presetHistoryStore.clearSavedWaveStyle()
        loadInitialWave(autoPlay = autoPlay, source = TrackPlaySource.PLAY)
    }

    fun playWaveTrack() {
        playWaveTrack(waveCurrentIndex, TrackPlaySource.PLAY, 0L)
    }

    private fun playFirstRecommendation(source: TrackPlaySource, crossfadeMs: Long = 0L) {
        val index = recommendedIndex(0)
        if (index == null) {
            playbackManager?.resetLoadingFlags()
            releasePlaybackWakeLock()
            onError?.invoke("В рекомендациях Моей волны пока только недавно сыгранные треки")
        } else {
            playWaveTrack(index, source, crossfadeMs)
        }
    }

    override fun playWaveTrack(index: Int, source: TrackPlaySource, crossfadeMs: Long) {
        playWaveTrackInternal(index, source, crossfadeMs, triggerReplenish = true)
    }

    override fun playWaveTrackManually(index: Int, source: TrackPlaySource, crossfadeMs: Long) {
        if (index < 0 || index >= waveTracks.size) {
            playbackManager?.resetLoadingFlags()
            return
        }
        if (index == waveCurrentIndex) {
            playWaveTrack(index, source, crossfadeMs)
            return
        }
        val oldTrack = currentWaveTrack
        val targetTrack = waveTracks[index]
        if (oldTrack != null && !PlaybackQueueManager.isSameTrack(oldTrack, targetTrack.id)) {
            recordPastTrack(oldTrack)
            waveFutureTracks.clear()
        }
        if (isOurWaveActive) {
            feedbackCoordinator.markPendingManualFocus(targetTrack)
            playWaveTrackInternal(index, source, crossfadeMs, triggerReplenish = false)
        } else {
            playWaveTrackInternal(index, source, crossfadeMs, triggerReplenish = true)
        }
    }

    private fun playWaveTrackInternal(
        index: Int,
        source: TrackPlaySource,
        crossfadeMs: Long,
        triggerReplenish: Boolean,
    ) {
        if (index < 0 || index >= waveTracks.size) {
            playbackManager?.resetLoadingFlags()
            return
        }
        pendingAutoAdvanceSource = null
        pendingAutoAdvanceCrossfadeMs = 0L
        val track = waveTracks[index]
        waveCurrentIndex = index
        isWaveMode = true
        activeWaveTrack = track
        onTrackPlaybackStarted(track)
        AppLogger.d("WaveManager", "🌊 Волна: Воспроизведение трека [$index/${waveTracks.size}]: ${track.title}")

        if (triggerReplenish) {
            val remainingAhead = waveTracks.size - (index + 1)
            if (remainingAhead <= replenishThreshold() && replenishmentJob?.isActive != true) {
                replenishWaveAhead(null, track)
            }
        }

        launchWavePlayback(track, source, crossfadeMs)
    }

    fun playWaveTrackDirect(
        track: FullTrackInfo,
        source: TrackPlaySource = TrackPlaySource.PLAY,
        crossfadeMs: Long = 0L,
        insertBeforeCurrent: Boolean = source == TrackPlaySource.PREV,
    ) {
        pendingAutoAdvanceSource = null
        pendingAutoAdvanceCrossfadeMs = 0L
        isWaveMode = true
        activeWaveTrack = track
        val idx = waveTracks.indexOfFirst { it.id == track.id }
        if (idx != -1) {
            waveCurrentIndex = idx
        } else {
            // При шаге назад отсутствующий трек вставляем выше текущего, при шаге вперёд — ниже,
            // чтобы порядок очереди в UI не переворачивался.
            val insertIdx = (if (insertBeforeCurrent) waveCurrentIndex else waveCurrentIndex + 1)
                .coerceIn(0, waveTracks.size)
            waveTracks.add(insertIdx, track)
            waveCurrentIndex = insertIdx
        }
        onTrackPlaybackStarted(track)
        AppLogger.d("WaveManager", "🌊 Волна: Воспроизведение трека из истории [$waveCurrentIndex/${waveTracks.size}]: ${track.title}")
        launchWavePlayback(track, source, crossfadeMs)
    }

    private fun launchWavePlayback(track: FullTrackInfo, source: TrackPlaySource, crossfadeMs: Long) {
        playbackManager?.playTrack(
            targetTrackId = track.id,
            targetTrackTitle = track.title,
            targetArtistName = track.artists.joinToString { it.name },
            targetAlbumId = track.albums.firstOrNull()?.id,
            targetCoverUri = track.coverUri,
            isManualSelection = false,
            isWave = true,
            source = source,
            crossfadeMs = crossfadeMs,
        )
    }

    private fun onTrackPlaybackStarted(track: FullTrackInfo) {
        val startTs = currentIsoUtcTimestamp()
        val playId = generatePlayUuid()
        trackStartTimestamps[track.id] = startTs
        trackPlayIds[track.id] = playId
        if (!isOurWaveActive) {
            rotorController.notifyTrackStarted(track, startTs)
        }
    }

    override fun playPrevWaveTrack() {
        try {
            if (!isWaveMode) {
                if (waveTracks.isNotEmpty()) {
                    playWaveTrack(waveCurrentIndex, source = TrackPlaySource.PREV)
                } else {
                    playbackManager?.resetLoadingFlags()
                }
                return
            }

            if (wavePastTracks.isEmpty()) {
                AppLogger.d("WaveManager", "🌊 Волна: История назад пуста (достигнут лимит 5 треков)")
                playbackManager?.resetLoadingFlags()
                val currentPos = playbackManager?.positionMs ?: 0L
                if (currentPos > 2000L) {
                    playbackManager?.seekTo(0L)
                }
                return
            }

            playbackManager?.setLoadingFlags(next = false, prev = true, play = false)

            val current = currentWaveTrack
            if (current != null) {
                waveFutureTracks.removeAll { it.id == current.id }
                waveFutureTracks.add(0, current)
                while (waveFutureTracks.size > 5) {
                    waveFutureTracks.removeLastOrNull()
                }
            }

            val prevTrack = wavePastTracks.removeLastOrNull() ?: run {
                AppLogger.e("WaveManager", "🌊 Волна: Не удалось извлечь предыдущий трек из истории")
                playbackManager?.setLoadingFlags(next = false, prev = false, play = false)
                return
            }
            waveFutureTracks.removeAll { it.id == prevTrack.id }
            AppLogger.d("WaveManager", "🌊 Волна: Назад к треку [в истории назад: ${wavePastTracks.size}, вперед: ${waveFutureTracks.size}]: ${prevTrack.title}")
            playWaveTrackDirect(prevTrack, source = TrackPlaySource.PREV)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            AppLogger.e("WaveManager", "Ошибка в playPrevWaveTrack: ${t.message}", t)
            playbackManager?.setLoadingFlags(next = false, prev = false, play = false)
        }
    }

    override fun playNextWaveTrack(crossfadeMs: Long, source: TrackPlaySource) {
        playbackManager?.setLoadingFor(source)

        val current = currentWaveTrack
        while (waveFutureTracks.firstOrNull()?.id?.let { it == current?.id } == true) {
            waveFutureTracks.removeAt(0)
        }

        if (waveFutureTracks.isNotEmpty()) {
            if (current != null) recordPastTrack(current)
            val nextTrack = waveFutureTracks.removeAt(0)
            AppLogger.d("WaveManager", "🌊 Волна: Вперед по истории к треку [в истории вперед: ${waveFutureTracks.size}]: ${nextTrack.title}")
            playWaveTrackDirect(nextTrack, source = source, crossfadeMs = crossfadeMs, insertBeforeCurrent = false)
        } else {
            skipWaveTrack(crossfadeMs = crossfadeMs, source = source)
        }
    }

    override fun resumeOrLoadWave(autoPlay: Boolean, source: TrackPlaySource) {
        if (waveTracks.isNotEmpty()) {
            if (autoPlay) {
                val current = waveTracks.getOrNull(waveCurrentIndex)
                val playingId = playbackManager?.trackId
                if (current != null && (PlaybackQueueManager.isSameTrack(current, playingId) || !isRecentRepeat(current))) {
                    playWaveTrack(waveCurrentIndex, source)
                } else {
                    val index = recommendedIndex(waveCurrentIndex)
                    if (index != null) {
                        playWaveTrack(index, source)
                    } else if (isWaveMode) {
                        loadNextWaveBatchAfterNaturalCompletion(current)
                    } else if (currentWaveSeeds.isNotEmpty()) {
                        startThematicWave(currentWaveTitle, currentWaveSeeds, autoPlay = true, source = source)
                    } else {
                        loadInitialWave(autoPlay = true, source = source)
                    }
                }
            }
        } else if (currentWaveSeeds.isNotEmpty()) {
            startThematicWave(currentWaveTitle, currentWaveSeeds, autoPlay = autoPlay, source = source)
        } else {
            loadInitialWave(autoPlay = autoPlay, source = source)
        }
    }

    fun togglePlayPauseWave() {
        val pm = playbackManager
        if (isWaveMode && pm?.trackId != null) {
            pm.togglePlayPause()
        } else {
            resumeOrLoadWave(autoPlay = true, source = TrackPlaySource.PLAY)
        }
    }

    fun skipWaveTrack(crossfadeMs: Long = 0L, source: TrackPlaySource = TrackPlaySource.NEXT) {
        if (!isWaveMode) {
            if (waveTracks.isNotEmpty()) {
                val nextIndex = if (waveCurrentIndex + 1 < waveTracks.size) waveCurrentIndex + 1 else 0
                val index = recommendedIndex(nextIndex)
                if (index != null) playWaveTrack(index, source, crossfadeMs)
                else playbackManager?.resetLoadingFlags()
            } else {
                playbackManager?.resetLoadingFlags()
            }
            return
        }

        if (isOurWaveActive) {
            skipOurWaveTrack(crossfadeMs, source)
            return
        }

        val nextIndex = recommendedIndex(waveCurrentIndex + 1, currentWaveTrack?.id)
        if (nextIndex != null) {
            val oldTrack = currentWaveTrack
            if (oldTrack != null) recordPastTrack(oldTrack)
            waveFutureTracks.clear()
            playWaveTrackInternal(nextIndex, source, crossfadeMs, triggerReplenish = false)
            if (getAccessToken().isNotBlank()) {
                rotorController.refreshTailAfterSkip(oldTrack, waveTracks[waveCurrentIndex])
            }
            return
        }

        val current = currentWaveTrack
        if (rotorController.hasActiveSession) {
            if (current != null) recordPastTrack(current)
            waveFutureTracks.clear()
        }
        rotorController.loadBatchAfterExhaustedSkip(current, source, crossfadeMs)
    }

    private fun skipOurWaveTrack(crossfadeMs: Long, source: TrackPlaySource) {
        val oldTrack = currentWaveTrack
        val flushedStreamError = oldTrack?.let { playbackManager?.lastFlushedOutcomeFor(it.id) }
            ?.takeIf { source == TrackPlaySource.PLAY && it.endReason == PlaybackEndReason.STREAM_ERROR }
        val moodAction = if (oldTrack != null) {
            feedbackCoordinator.evaluateSkipOutcome(
                oldTrack = oldTrack,
                flushedStreamError = flushedStreamError,
                interaction = playbackManager?.currentTrackInteractionSnapshot(),
            )
        } else {
            SessionMoodAction()
        }
        moodAction.dropOriginSeedId?.let(ourWaveBatchController::dropOriginSeedFromTail)
        if (moodAction.triggeredSkipStreak > 0 || moodAction.shouldRebuildTail) {
            ourWaveBatchController.pruneRejectedTracksFromTail(dropRejectedSeeds = moodAction.shouldRebuildTail)
        }

        if (oldTrack != null) recordPastTrack(oldTrack)
        waveFutureTracks.clear()

        if (ourWaveBatchController.shouldReplaceQueueImmediatelyOnSkip(moodAction)) {
            // Drop stale tracks from the rejected phase so the next track starts directly from the new batch.
            val keepCount = (waveCurrentIndex + 1).coerceIn(0, waveTracks.size)
            while (waveTracks.size > keepCount) {
                waveTracks.removeAt(waveTracks.lastIndex)
            }
            playbackManager?.onQueueUpdated()
            ourWaveBatchController.loadNextBatch(oldTrack, crossfadeMs = crossfadeMs, source = source)
            return
        }

        val nextIndex = recommendedIndex(waveCurrentIndex + 1, oldTrack?.id)
        if (nextIndex != null) {
            playWaveTrackInternal(nextIndex, source, crossfadeMs, triggerReplenish = false)
            val nextTrack = waveTracks[waveCurrentIndex]
            val remainingAhead = waveTracks.size - (waveCurrentIndex + 1)
            ourWaveBatchController.handlePostSkipTail(
                oldTrack = oldTrack,
                nextTrack = nextTrack,
                moodAction = moodAction,
                remainingAhead = remainingAhead,
                replenishThreshold = replenishThreshold(),
            )
        } else {
            ourWaveBatchController.loadNextBatch(oldTrack, crossfadeMs = crossfadeMs, source = source)
        }
    }

    override fun onWaveTrackFinished(crossfadeMs: Long) {
        if (!isWaveMode) return
        if (playbackManager?.isPlayingUpNextTrack == true) {
            AppLogger.d("WaveManager", "🌊 Волна: доиграл трек очереди, фидбек Волне не отправляется")
            playbackManager?.playNextTrack(source = TrackPlaySource.PLAY, crossfadeMs = crossfadeMs)
            return
        }

        val current = currentWaveTrack
        if (current != null) recordWaveTrackFinished(current)
        val finishedMoodAction = if (isOurWaveActive && current != null) {
            feedbackCoordinator.evaluateNaturalCompletion(
                current = current,
                flushed = playbackManager?.lastFlushedOutcomeFor(current.id),
                fallbackDurationMs = playbackManager?.durationMs ?: 0L,
            )
        } else {
            SessionMoodAction()
        }

        while (waveFutureTracks.firstOrNull()?.id?.let { it == current?.id } == true) {
            waveFutureTracks.removeAt(0)
        }

        if (waveFutureTracks.isNotEmpty()) {
            val nextTrack = waveFutureTracks.removeAt(0)
            AppLogger.d("WaveManager", "🌊 Волна: трек доиграл. Переход к следующему из истории: ${nextTrack.title}")
            playWaveTrackDirect(nextTrack, source = TrackPlaySource.PLAY, crossfadeMs = crossfadeMs, insertBeforeCurrent = false)
            return
        }

        val nextIndex = recommendedIndex(waveCurrentIndex + 1, current?.id)
        if (nextIndex != null) {
            AppLogger.d("WaveManager", "🌊 Волна: трек доиграл. Переходим к следующему треку пачки ($nextIndex/${waveTracks.size})")
            playWaveTrackInternal(nextIndex, TrackPlaySource.PLAY, crossfadeMs, triggerReplenish = false)
            val nextTrack = waveTracks[waveCurrentIndex]
            if (isOurWaveActive && current != null && finishedMoodAction.shouldRebuildTail) {
                ourWaveBatchController.rebuildTail(current, nextTrack, finishedMoodAction.reason)
                return
            }
            val remainingAhead = waveTracks.size - (waveCurrentIndex + 1)
            if (remainingAhead <= replenishThreshold()) {
                replenishWaveAhead(current, nextTrack)
            }
            return
        }

        if (isWaveLoading && replenishmentJob?.isActive == true) {
            queuePendingAdvance(TrackPlaySource.PLAY, crossfadeMs)
            return
        }
        AppLogger.d("WaveManager", "🌊 Волна: вся пачка из ${waveTracks.size} треков доиграла. Запрашиваем следующую пачку...")
        loadNextWaveBatchAfterNaturalCompletion(current, crossfadeMs = crossfadeMs)
    }

    override fun reportWaveTrackFinished(trackId: String?) {
        if (!isWaveMode) return
        val current = currentWaveTrack ?: return
        if (trackId != null && !PlaybackQueueManager.isSameTrack(current, trackId)) return
        recordWaveTrackFinished(current)
        if (isOurWaveActive) {
            feedbackCoordinator.evaluateNaturalCompletion(
                current = current,
                flushed = playbackManager?.lastFlushedOutcomeFor(current.id),
                fallbackDurationMs = playbackManager?.durationMs ?: 0L,
            )
        }
    }

    private fun recordWaveTrackFinished(current: FullTrackInfo) {
        recordPastTrack(current)
        if (!isOurWaveActive) {
            rotorController.recordTrackFinished(current)
        }
    }

    private fun replenishWaveAhead(finishedTrack: FullTrackInfo?, currentPlayingTrack: FullTrackInfo) {
        if (isOurWaveActive) {
            ourWaveBatchController.replenishAhead(finishedTrack, currentPlayingTrack)
        } else if (getAccessToken().isNotBlank()) {
            rotorController.replenishAhead(finishedTrack, currentPlayingTrack)
        }
    }

    fun loadNextWaveBatchAfterNaturalCompletion(lastFinishedTrack: FullTrackInfo? = null, crossfadeMs: Long = 0L) {
        if (!isWaveMode) return
        if (isWaveLoading && replenishmentJob?.isActive == true) {
            queuePendingAdvance(TrackPlaySource.PLAY, crossfadeMs)
            return
        }
        if (isOurWaveActive) {
            ourWaveBatchController.loadNextBatch(lastFinishedTrack, crossfadeMs = crossfadeMs, source = TrackPlaySource.PLAY)
        } else {
            rotorController.loadNextBatchAfterNaturalCompletion(lastFinishedTrack, crossfadeMs)
        }
    }

    fun removeTrackFromQueue(trackId: String, playNextIfCurrent: Boolean = false) {
        val removedIndices = waveTracks.indices.filter { PlaybackQueueManager.isSameTrack(waveTracks[it], trackId) }
        val removedCurrent = waveTracks.getOrNull(waveCurrentIndex)?.let { PlaybackQueueManager.isSameTrack(it, trackId) } == true
        for (idx in removedIndices.asReversed()) {
            waveTracks.removeAt(idx)
            if (idx < waveCurrentIndex) {
                waveCurrentIndex--
            }
        }
        wavePastTracks.removeAll { PlaybackQueueManager.isSameTrack(it, trackId) }
        waveFutureTracks.removeAll { PlaybackQueueManager.isSameTrack(it, trackId) }
        val searchStart = (if (removedCurrent) waveCurrentIndex else waveCurrentIndex + 1).coerceAtLeast(0)
        waveCurrentIndex = if (waveTracks.isEmpty()) 0 else waveCurrentIndex.coerceIn(0, waveTracks.lastIndex)
        if (removedCurrent) {
            activeWaveTrack = waveTracks.getOrNull(waveCurrentIndex)
        }
        if (removedIndices.isNotEmpty()) {
            playbackManager?.onQueueUpdated()
        }
        if (playNextIfCurrent && isWaveMode) {
            val nextIndex = recommendedIndex(searchStart, trackId)
            if (nextIndex != null) {
                playWaveTrack(nextIndex, TrackPlaySource.PLAY)
            } else {
                loadNextWaveBatchAfterNaturalCompletion(null)
            }
        }
    }

    fun resetWaveMode() {
        isWaveMode = false
        pendingAutoAdvanceSource = null
        pendingAutoAdvanceCrossfadeMs = 0L
        replenishmentJob?.cancel()
        ourWaveBatchController.clearActiveTailRebuildPhase()
        rotorController.clearPendingFeedbacks()
        feedbackCoordinator.clearReinforcedKeys()
        trackStartTimestamps.clear()
        trackPlayIds.clear()
    }
}
