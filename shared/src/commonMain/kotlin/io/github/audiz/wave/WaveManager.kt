package io.github.audiz.wave

import io.github.audiz.player.NETWORK_ERROR_MESSAGE
import io.github.audiz.player.looksLikeNetworkError
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import io.github.audiz.DispatcherIO
import kotlinx.coroutines.withContext
import io.github.audiz.TrackPlaySource
import io.github.audiz.api.MusicRepository
import io.github.audiz.api.RotorFeedbackItem
import io.github.audiz.api.WaveCatalogParser
import io.github.audiz.models.RotorSessionResponse
import io.github.audiz.models.WavePersonalCatalog
import io.github.audiz.models.WaveThemeCategory
import io.github.audiz.models.WaveThemeOption
import io.github.audiz.api.currentIsoUtcTimestamp
import io.github.audiz.api.generatePlayUuid
import io.github.audiz.loadWaveCatalogCache
import io.github.audiz.models.LastPlaybackSession
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackEndReason
import io.github.audiz.player.PlaybackInteractionSnapshot
import io.github.audiz.player.PlaybackManager
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.player.WavePlaybackBridge
import io.github.audiz.player.isValidTrackCompletion
import io.github.audiz.AppConfigKeys
import io.github.audiz.loadAppConfig
import io.github.audiz.releasePlaybackWakeLock
import io.github.audiz.saveAppConfig
import io.github.audiz.saveWaveCatalogCache
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.currentTimeMillis
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.localTimezoneOffsetMs
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.ai.AiDailyWaveCard
import io.github.audiz.wave.ai.AiRecoveryStrategy
import io.github.audiz.wave.ai.AiTimelineEntry
import io.github.audiz.wave.ai.AiTimelineVerdict
import io.github.audiz.wave.ai.AiWaveCoordinator
import io.github.audiz.wave.ai.AiWaveSessionContext
import io.github.audiz.wave.ai.PersistedAiWaveContext
import io.github.audiz.wave.microai.ArtistNameNormalizer
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.MicroAiRanker
import io.github.audiz.wave.microai.MicroAiRankingContext
import io.github.audiz.wave.microai.MicroAiTrainingEvent
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.wave.telemetry.WaveTelemetryOutcomeInput
import io.github.audiz.wave.telemetry.WaveTelemetryQueueStore
import kotlin.math.tanh
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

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
    private val canReprobeYouTubeNow: (() -> Boolean)? = null,
) : WavePlaybackBridge {
    private val ourWaveEngine: OurWaveEngine? by lazy { ourWaveEngineProvider?.invoke() }
    private val ourWaveSessionMood = OurWaveSessionMood()
    internal val sessionRepulsionRing = SessionRepulsionRing()
    private var ourWaveTraceLogger: OurWaveTraceLogger? = null
    private var waveTelemetryQueueStore: WaveTelemetryQueueStore? = null
    private var getTrackAudioFeatures: (FullTrackInfo) -> TrackAudioFeatures? = { null }
    private var microAiTasteModelStore: TasteModelStore? = null
    private var remoteWaveCoordinator: io.github.audiz.wave.remote.RemoteWaveCoordinator? = null
    private var switchbackController: io.github.audiz.wave.microai.WaveSwitchbackController? = null
    private var getArtistVectorMap: () -> ArtistVectorMap? = { null }
    private var getLikedTracksVersion: () -> Long = { -1L }
    private var getLikedTracksSnapshot: () -> List<LikedTrackEntry> = { emptyList() }
    private var getHiddenArtistsVersion: () -> Long = { -1L }
    private var getHiddenArtistsSnapshot: () -> Set<String> = { emptySet() }
    private var getSimilarityGraphSnapshot: () -> ArtistSimilarityGraph = { ArtistSimilarityGraph.EMPTY }
    private var isTrackCurrentlyLiked: (FullTrackInfo) -> Boolean = { true }
    private var aiWaveCoordinatorProvider: (() -> AiWaveCoordinator)? = null
    private val aiWaveCoordinator: AiWaveCoordinator?
        get() = aiWaveCoordinatorProvider?.invoke()
    private var playbackManager: PlaybackManager? = null

    var activeAiWaveContext by mutableStateOf<AiWaveSessionContext?>(null)
        private set
    private val recentAiTimeline = ArrayDeque<AiTimelineEntry>()
    private var outcomesSinceLastAiRecovery: Int = AI_RECOVERY_MIN_GAP
    private var lastAiRecoveryAtMs: Long = 0L
    private var lastProxyRecoveryAtMs: Long = 0L
    private var preLockedTrackId: String? = null
    private var preLockedMoodAction: SessionMoodAction? = null
    private val sessionReinforcedTrackKeys = LinkedHashSet<String>()
    private data class WaveQueuedTrackMeta(
        val batchId: String?,
        val batchPos: Int,
        val traceItem: WaveScoreTraceItem?,
        val source: String? = null,
        val abTest: Boolean? = null,
        val switchbackExp: String? = null,
        val switchbackArm: String? = null,
        val switchbackBlockId: String? = null,
        val batchPhase: WaveMoodPhase? = null,
        val batchShiftRatio: Float? = null,
        val remoteModelVersion: Int? = null,
    )

    private data class ActiveWaveTrackStartSnapshot(
        val trackId: String,
        val batchId: String?,
        val queuePos: Int,
        val phaseAtStart: WaveMoodPhase,
        val confidenceAtStart: Float,
        val propensity: Float,
        val explored: Boolean,
        val freshBeforePlay: Float?,
        val artistWeightBeforePlay: Float?,
        val isLikedBeforePlay: Boolean,
        val isSoftLikedBeforePlay: Boolean,
        val sessionArtistCooldownBeforePlay: Boolean,
        val scoreBreakdown: WaveScoreTraceItem?,
        val source: String? = null,
        val abTest: Boolean? = null,
        val switchbackExp: String? = null,
        val switchbackArm: String? = null,
        val switchbackBlockId: String? = null,
        val microAiLogit: Float? = null,
        val microAiFeatures: FloatArray? = null,
        val microAiMode: OurWaveMode = OurWaveMode.PERSONAL,
        val microAiArtistKey: String = "",
        val microAiArtistSlot: Int = -1,
        val microAiArtistAffinity: Float = 0f,
        val microAiFocusedArtist: Boolean = false,
        val priorScore: Float? = null,
        val personalOffset: Float? = null,
        val acousticOffset: Float? = null,
        val reasonCode: String? = null,
        val itemVerifyToken: ULong? = null,
        val frozenPhase: WaveMoodPhase? = null,
        val frozenShiftRatio: Float? = null,
        val remoteModelVersion: Int? = null,
    )

    private var activeTailRebuildHasAiRecovery: Boolean = false
    private var activeTailRebuildPhase: WaveMoodPhase? = null
    private var tailRebuildToken: Long = 0L
    private val batchMetaByTrackId = LinkedHashMap<String, WaveQueuedTrackMeta>()
    private var activeWaveStartSnapshot: ActiveWaveTrackStartSnapshot? = null
    private var likedDuringCurrentPlayTrackId: String? = null
    private var dislikedDuringCurrentPlayTrackId: String? = null
    private var lastEvaluatedOurWavePlayId: String? = null

    internal fun attachOurWaveTraceLogger(logger: OurWaveTraceLogger) {
        this.ourWaveTraceLogger = logger
    }

    internal fun attachTelemetryQueue(
        queueStore: WaveTelemetryQueueStore,
        getAudioFeatures: (FullTrackInfo) -> TrackAudioFeatures? = { null },
    ) {
        this.waveTelemetryQueueStore = queueStore
        this.getTrackAudioFeatures = getAudioFeatures
    }

    internal fun attachMicroAi(
        tasteModelStore: TasteModelStore,
        getArtistVectorMap: () -> ArtistVectorMap?,
        getLikedTracksVersion: () -> Long = { -1L },
        getLikedTracks: () -> List<LikedTrackEntry>,
        getHiddenArtistsVersion: () -> Long = { -1L },
        getHiddenArtists: () -> Set<String>,
        getSimilarityGraph: () -> ArtistSimilarityGraph,
        isTrackLiked: (FullTrackInfo) -> Boolean = { true },
        switchbackController: io.github.audiz.wave.microai.WaveSwitchbackController? = null,
    ) {
        this.microAiTasteModelStore = tasteModelStore
        this.getArtistVectorMap = getArtistVectorMap
        this.getLikedTracksVersion = getLikedTracksVersion
        this.getLikedTracksSnapshot = getLikedTracks
        this.getHiddenArtistsVersion = getHiddenArtistsVersion
        this.getHiddenArtistsSnapshot = getHiddenArtists
        this.getSimilarityGraphSnapshot = getSimilarityGraph
        this.isTrackCurrentlyLiked = isTrackLiked
        this.switchbackController = switchbackController
    }

    internal fun attachAiWaveCoordinator(provider: () -> AiWaveCoordinator) {
        this.aiWaveCoordinatorProvider = provider
    }

    internal fun attachRemoteWaveCoordinator(coordinator: io.github.audiz.wave.remote.RemoteWaveCoordinator) {
        this.remoteWaveCoordinator = coordinator
    }

    fun attachPlayback(playback: PlaybackManager) {
        this.playbackManager = playback
    }

    var ynisonWaveSessionId by mutableStateOf<String?>(null)
        private set
    var isFetchingYnison by mutableStateOf(false)
        private set
    var ynisonHost by mutableStateOf<String?>(null)
        private set
    var ynisonError by mutableStateOf<String?>(null)
        private set

    var waveRadioSessionId by mutableStateOf<String?>(null)
        private set
    var waveBatchId by mutableStateOf<String?>(null)
        private set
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
    var isWaveFallback by mutableStateOf(false)
        private set
    val activeWaveSource: WaveEngineSource
        get() = effectiveWaveSource ?: resolveWaveEngineSource(currentWaveSeeds)

    companion object {
        private const val MAX_WAVE_PAST_TRACKS = 20
        private const val MAX_AI_TIMELINE_ENTRIES = 12
        private const val MAX_SESSION_REINFORCED_KEYS = 256
        private const val AI_RECOVERY_MIN_GAP = 4
        private const val AI_RECOVERY_COOLDOWN_MS = 50_000L
        private const val PROXY_RECOVERY_DEBOUNCE_MS = 12_000L
        val ALL_STYLE_PRESETS: List<ThematicWavePreset> = listOf(
            ThematicWavePreset("Рок", listOf("genre:rock")),
            ThematicWavePreset("Поп", listOf("genre:pop")),
            ThematicWavePreset("Поп-рок", listOf("genre:pop-rock")),
            ThematicWavePreset("Хип-хоп", listOf("genre:rap")),
            ThematicWavePreset("Электроника", listOf("genre:electronic")),
            ThematicWavePreset("Метал", listOf("genre:metal")),
            ThematicWavePreset("Джаз", listOf("genre:jazz")),
            ThematicWavePreset("Инди", listOf("genre:indie")),
            ThematicWavePreset("Панк", listOf("genre:punk")),
            ThematicWavePreset("Lo-Fi", listOf("genre:lofi")),
            ThematicWavePreset("Классика", listOf("genre:classical")),
            ThematicWavePreset("R&B", listOf("genre:rnb")),
            ThematicWavePreset("Фолк", listOf("genre:folk")),
            ThematicWavePreset("Саундтреки", listOf("genre:soundtrack")),
            ThematicWavePreset("Диско", listOf("genre:disco")),
            ThematicWavePreset("Блюз", listOf("genre:blues")),
            ThematicWavePreset("Альтернатива", listOf("genre:alternative")),
            ThematicWavePreset("Эмбиент", listOf("genre:ambient")),
            ThematicWavePreset("Регги", listOf("genre:reggae")),
            ThematicWavePreset("Синти-поп", listOf("genre:synthpop")),
            ThematicWavePreset("Фанк", listOf("genre:funk"))
        )

        val LOCAL_FALLBACK_CATEGORIES: List<WaveThemeCategory> = listOf(
            WaveThemeCategory(
                id = "diversity",
                title = "Характер",
                items = listOf(
                    WaveThemeOption("diversity:discover", "Незнакомое", listOf("diversity:discover"), "diversity"),
                    WaveThemeOption("diversity:favorite", "Любимое", listOf("diversity:favorite"), "diversity"),
                    WaveThemeOption("diversity:popular", "Популярное", listOf("diversity:popular"), "diversity")
                )
            ),
            WaveThemeCategory(
                id = "mood",
                title = "Настроение",
                items = listOf(
                    WaveThemeOption("mood:active", "Бодрое", listOf("mood:active"), "mood"),
                    WaveThemeOption("mood:calm", "Спокойное", listOf("mood:calm"), "mood"),
                    WaveThemeOption("mood:fun", "Весёлое", listOf("mood:fun"), "mood"),
                    WaveThemeOption("mood:sad", "Грустное", listOf("mood:sad"), "mood")
                )
            ),
            WaveThemeCategory(
                id = "language",
                title = "Язык",
                items = listOf(
                    WaveThemeOption("language:russian", "На русском", listOf("language:russian"), "language"),
                    WaveThemeOption("language:not-russian", "Иностранное", listOf("language:not-russian"), "language")
                )
            ),
            WaveThemeCategory(
                id = "genre",
                title = "Жанры",
                items = ALL_STYLE_PRESETS.map { preset ->
                    WaveThemeOption(
                        id = preset.seeds.joinToString(","),
                        title = preset.title,
                        seeds = preset.seeds,
                        categoryId = "genre",
                        subtitle = preset.subTitle
                    )
                }
            )
        )
    }

    val personalWaveStations: SnapshotStateList<WaveThemeOption> = mutableStateListOf()
    val waveCategories: SnapshotStateList<WaveThemeCategory> = mutableStateListOf<WaveThemeCategory>().apply {
        addAll(LOCAL_FALLBACK_CATEGORIES)
    }
    var isWaveCatalogLoading by mutableStateOf(false)
        private set
    private var waveCatalogJob: Job? = null

    fun loadWaveCatalog(forceRefresh: Boolean = false) {
        if (!forceRefresh && waveCatalogJob?.isActive == true) return
        waveCatalogJob?.cancel()
        waveCatalogJob = scope.launch {
            isWaveCatalogLoading = true
            try {
                val storagePath = getMusicStoragePath()
                if (personalWaveStations.isEmpty() && storagePath.isNotBlank()) {
                    val cached = try {
                        withContext(DispatcherIO) { loadWaveCatalogCache(storagePath) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    if (cached != null && !cached.isEmpty) {
                        applyWaveCatalog(cached)
                    }
                }

                if (getAccessToken().isNotBlank()) {
                    try {
                        val catalog = withContext(DispatcherIO) {
                            repository.getWavePersonalCatalog()
                        }
                        if (!catalog.isEmpty) {
                            applyWaveCatalog(catalog)
                            if (storagePath.isNotBlank()) {
                                withContext(DispatcherIO) {
                                    saveWaveCatalogCache(storagePath, catalog)
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLogger.e("WaveManager", "Ошибка загрузки каталога тем Волны: ${e.message}", e)
                    }
                }
            } finally {
                isWaveCatalogLoading = false
            }
        }
    }

    private fun applyWaveCatalog(catalog: WavePersonalCatalog) {
        if (catalog.personalStations.isNotEmpty()) {
            personalWaveStations.clear()
            personalWaveStations.addAll(catalog.personalStations)
        }
        val merged = WaveCatalogParser.mergeCategories(catalog.categories + LOCAL_FALLBACK_CATEGORIES)
        if (merged.isNotEmpty()) {
            waveCategories.clear()
            waveCategories.addAll(merged)
        }
    }

    fun buildQuickWaveChips(
        artistWaves: List<WaveThemeOption> = emptyList(),
        limit: Int = 4,
        includeOnlineOurWave: Boolean = true,
    ): List<ThematicWavePreset> {
        val result = mutableListOf<ThematicWavePreset>()
        val seenSeeds = mutableSetOf<List<String>>()
        fun addUnique(preset: ThematicWavePreset): Boolean {
            if (preset.seeds.isEmpty() || !seenSeeds.add(preset.seeds)) return false
            if (!includeOnlineOurWave && resolveWaveEngineSource(preset.seeds) == WaveEngineSource.OUR_YOUTUBE) return false
            result.add(preset)
            return result.size >= limit
        }

        for (recent in recentThematicWaves.take(2)) {
            if (addUnique(recent)) return result
        }
        personalWaveStations.firstOrNull()?.let { station ->
            if (addUnique(ThematicWavePreset(station.title, station.seeds, station.subtitle))) return result
        }
        waveCategories.firstOrNull { it.id == "diversity" || it.id == "mood" }?.items?.firstOrNull()?.let { option ->
            if (addUnique(ThematicWavePreset(option.title, option.seeds, option.subtitle))) return result
        }
        artistWaves.firstOrNull()?.let { artist ->
            if (addUnique(ThematicWavePreset(artist.title, artist.seeds, artist.subtitle))) return result
        }
        for (station in personalWaveStations.drop(1)) {
            if (addUnique(ThematicWavePreset(station.title, station.seeds, station.subtitle))) return result
        }
        for (cat in waveCategories.filter { it.id != "genre" }) {
            for (opt in cat.items) {
                if (addUnique(ThematicWavePreset(opt.title, opt.seeds, opt.subtitle))) return result
            }
        }
        for (preset in defaultThematicWaves) {
            if (addUnique(preset)) return result
        }
        return result
    }

    val defaultThematicWaves: SnapshotStateList<ThematicWavePreset> = mutableStateListOf()

    fun refreshDefaultThematicWaves() {
        val available = ALL_STYLE_PRESETS.filterNot { preset ->
            recentThematicWaves.any { it.title.equals(preset.title, ignoreCase = true) || it.seeds == preset.seeds }
        }
        val selected = available.shuffled().take(3)
        defaultThematicWaves.clear()
        defaultThematicWaves.addAll(selected)
    }

    val recentThematicWaves: SnapshotStateList<ThematicWavePreset> = mutableStateListOf()
    private val waveJson = Json { ignoreUnknownKeys = true }

    internal fun persistAiWaveContext(seed: String, ctx: AiWaveSessionContext) {
        if (seed.isBlank()) return
        try {
            saveAppConfig(
                AppConfigKeys.LAST_AI_WAVE_CONTEXT,
                waveJson.encodeToString(PersistedAiWaveContext.from(seed, ctx)),
            )
        } catch (e: Throwable) {
            AppLogger.w("WaveManager", "Не удалось сохранить контекст ИИ-волны: ${e.message}")
        }
    }

    internal fun restorePersistedAiWaveContext(seed: String): AiWaveSessionContext? {
        if (seed.isBlank()) return null
        val raw = loadAppConfig(AppConfigKeys.LAST_AI_WAVE_CONTEXT)?.takeIf { it.isNotBlank() } ?: return null
        return try {
            waveJson.decodeFromString<PersistedAiWaveContext>(raw)
                .takeIf { it.seed == seed }
                ?.toSessionContext()
        } catch (_: Throwable) {
            null
        }
    }

    fun loadSavedWaveStyle(): ThematicWavePreset? {
        return try {
            val jsonStr = loadAppConfig(AppConfigKeys.LAST_WAVE_STYLE)
            if (!jsonStr.isNullOrBlank()) {
                waveJson.decodeFromString<ThematicWavePreset>(jsonStr)
            } else null
        } catch (e: Throwable) {
            null
        }
    }

    fun restoreWaveStyleFromConfig(): ThematicWavePreset? {
        val saved = loadSavedWaveStyle()
        if (saved != null && saved.seeds.isNotEmpty()) {
            currentWaveTitle = saved.title
            currentWaveSeeds = saved.seeds
            effectiveWaveSource = null
            isWaveFallback = false
            isWaveMode = true
            return saved
        }
        return null
    }

    init {
        loadRecentThematicWaves()
        refreshDefaultThematicWaves()
    }

    private fun loadRecentThematicWaves() {
        try {
            val jsonStr = loadAppConfig(AppConfigKeys.RECENT_THEMATIC_WAVES)
            if (!jsonStr.isNullOrBlank()) {
                val list = waveJson.decodeFromString<List<ThematicWavePreset>>(jsonStr)
                recentThematicWaves.clear()
                recentThematicWaves.addAll(list.take(3))
            }
        } catch (e: Throwable) {
            AppLogger.e("WaveManager", "Ошибка загрузки недавних волн: ${e.message}", e)
        }
    }

    private fun recordThematicWave(title: String?, seeds: List<String>) {
        if (seeds.isEmpty()) return
        val displayTitle = title?.takeIf { it.isNotBlank() } ?: "Моя Волна"
        val entry = ThematicWavePreset(displayTitle, seeds)

        val filtered = recentThematicWaves.filterNot { it.seeds == seeds || it.title == displayTitle }
        val updated = (listOf(entry) + filtered).take(3)

        recentThematicWaves.clear()
        recentThematicWaves.addAll(updated)

        try {
            val jsonStr = waveJson.encodeToString(updated)
            saveAppConfig(AppConfigKeys.RECENT_THEMATIC_WAVES, jsonStr)
        } catch (e: Throwable) {
            AppLogger.e("WaveManager", "Ошибка сохранения недавних волн: ${e.message}", e)
        }

        // Если запущенная волна была среди пресетов, заменяем её новым стилем
        if (defaultThematicWaves.any { it.title.equals(displayTitle, ignoreCase = true) || it.seeds == seeds }) {
            refreshDefaultThematicWaves()
        }
    }

    var activeWaveTrack by mutableStateOf<FullTrackInfo?>(null)
        private set

    val currentWaveTrack: FullTrackInfo?
        get() = activeWaveTrack ?: waveTracks.getOrNull(waveCurrentIndex)

    override fun isRecentWaveRepeat(track: FullTrackInfo): Boolean = isRecentRepeat(track)

    private fun recommendedIndex(start: Int, currentId: String? = null): Int? {
        val firstEligible = (start until waveTracks.size).firstOrNull {
            val track = waveTracks[it]
            track.id != currentId && !isRecentRepeat(track)
        } ?: return null

        val shouldSkip = shouldSkipRecommendedTrack ?: return firstEligible
        if (!shouldSkip(waveTracks[firstEligible])) return firstEligible
        return (firstEligible + 1 until minOf(firstEligible + 5, waveTracks.size)).firstOrNull {
            val track = waveTracks[it]
            track.id != currentId && !isRecentRepeat(track) && !shouldSkip(track)
        } ?: firstEligible
    }

    /** Try a few fresh batches when every recommendation in the response was already played. */
    private suspend fun findUnplayedBatch(initial: RotorSessionResponse, sessionId: String?): RotorSessionResponse {
        awaitRecentHistory()
        var response = initial
        if (sessionId == null) return response
        repeat(3) {
            val tracks = response.sequence.mapNotNull { it.track }
            if (response.terminated || tracks.isEmpty() || tracks.any { !isRecentRepeat(it) }) return response
            response = repository.getRotorNextTracks(
                radioSessionId = sessionId,
                feedbacks = emptyList(),
                remainingQueue = emptyList()
            )
        }
        return response
    }

    override fun getNextWaveTrackCandidate(): FullTrackInfo? {
        val currentId = currentWaveTrack?.id
        return getForwardWaveTrackCandidate() ?: recommendedIndex(waveCurrentIndex + 1, currentId)?.let(waveTracks::get)
    }

    override fun getForwardWaveTrackCandidate(): FullTrackInfo? =
        waveFutureTracks.firstOrNull { it.id != currentWaveTrack?.id }

    override fun getPreviousWaveTrackCandidate(): FullTrackInfo? = wavePastTracks.lastOrNull()

    override fun getWavePlaybackHistory(): List<FullTrackInfo> = wavePastTracks.toList()

    // 🌊 История навигации Моей Волны (до 5 треков назад / вперед):
    // Защита от повторов применяется к рекомендациям, история сохраняет порядок переходов.
    val wavePastTracks: SnapshotStateList<FullTrackInfo> = mutableStateListOf()
    val waveFutureTracks: SnapshotStateList<FullTrackInfo> = mutableStateListOf()

    private val pendingWaveFeedbacks = mutableListOf<RotorFeedbackItem>()
    private val waveTrackBatchMap = mutableMapOf<String, String>()
    private val trackStartTimestamps = mutableMapOf<String, String>()
    private val trackPlayIds = mutableMapOf<String, String>()
    private var replenishmentJob: Job? = null
    private var ourWaveAnchorTrack: FullTrackInfo? = null
    private var pendingAutoAdvanceSource: TrackPlaySource? = null
    private var pendingAutoAdvanceCrossfadeMs: Long = 0L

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
                if (wavePastTracks.lastOrNull()?.id != restoredTrack.id) {
                    wavePastTracks.add(restoredTrack)
                    if (wavePastTracks.size > MAX_WAVE_PAST_TRACKS) {
                        wavePastTracks.removeAt(0)
                    }
                }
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

    fun onNetworkOrProxyChanged() {
        ourWaveEngine?.clearYouTubeFailureCaches()
        if (!isWaveMode || !isOurWaveActive) return
        val mode = OurWaveSeeds.modeForSeeds(currentWaveSeeds)
        if (mode == OurWaveMode.OFFLINE) return
        val current = currentWaveTrack ?: return
        val hasNextRecommended = recommendedIndex(waveCurrentIndex + 1, current.id) != null
        val needsYouTubeRecovery = isWaveFallback ||
            (effectiveWaveSource != WaveEngineSource.OUR_YOUTUBE &&
                effectiveWaveSource != WaveEngineSource.OUR_MICROAI &&
                effectiveWaveSource != WaveEngineSource.OUR_SERVER)
        if (!needsYouTubeRecovery && hasNextRecommended) return
        val now = currentTimeMillis()
        if (lastProxyRecoveryAtMs > 0L && now - lastProxyRecoveryAtMs < PROXY_RECOVERY_DEBOUNCE_MS) return
        lastProxyRecoveryAtMs = now
        AppLogger.i("WaveManager", "🌊 Сеть/прокси обновлены — пробуем восстановить Нашу Волну на YouTube")
        rebuildOurWaveTail(
            triggerTrack = current,
            currentPlayingTrack = current,
            reason = "восстановление YouTube после смены прокси",
            isProxyRecovery = true,
        )
    }

    fun onRemoteWaveModeChanged(reason: String) {
        if (!isWaveMode || !isOurWaveActive) return
        val mode = OurWaveSeeds.modeForSeeds(currentWaveSeeds)
        if (mode != OurWaveMode.PERSONAL && mode != OurWaveMode.DISCOVER && mode != OurWaveMode.TRACK) return
        val current = currentWaveTrack ?: return
        AppLogger.i("WaveManager", "🌊 Настройки источника волны изменены ($reason) — обновляем хвост очереди")
        rebuildOurWaveTail(
            triggerTrack = current,
            currentPlayingTrack = current,
            reason = reason,
        )
    }

    val isOurWaveActive: Boolean
        get() = OurWaveSeeds.isOurWaveSeeds(currentWaveSeeds)

    /** Восстановить последний трек без автозапуска и загрузить продолжение волны. */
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
            initializeWave(autoPlay = false, source = TrackPlaySource.PLAY, restoredTrack = track)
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
            sessionReinforcedTrackKeys.clear()
            ourWaveSessionMood.reset()
            sessionRepulsionRing.reset()
            remoteWaveCoordinator?.resetSessionEvents()
            likedDuringCurrentPlayTrackId = null
            dislikedDuringCurrentPlayTrackId = null
            lastEvaluatedOurWavePlayId = null
            if (OurWaveSeeds.isOurWaveSeeds(seeds)) {
                waveTelemetryQueueStore?.startNewSession()
            }
            if (OurWaveSeeds.isOurWaveSeeds(seeds) &&
                !(remoteWaveCoordinator?.isConnectedAndEnabled == true && remoteWaveCoordinator?.isAbTestEnabled == false)
            ) {
                switchbackController?.onNewSessionStarted()
            }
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

    private fun initializeWave(autoPlay: Boolean, source: TrackPlaySource, restoredTrack: FullTrackInfo? = null) {
        currentWaveTitle = null
        currentWaveSeeds = emptyList()
        effectiveWaveSource = null
        isWaveFallback = false
        try {
            saveAppConfig(AppConfigKeys.LAST_WAVE_STYLE, "")
        } catch (e: Throwable) {
            AppLogger.e("WaveManager", "Ошибка сброса стиля волны: ${e.message}", e)
        }
        val token = getAccessToken()
        if (token.isBlank()) {
            if (ourWaveEngine != null) {
                startOurWaveBatch(
                    title = "Наша Волна",
                    seeds = listOf(OurWaveSeeds.PERSONAL),
                    autoPlay = autoPlay,
                    source = source,
                    restoredTrack = restoredTrack,
                )
            }
            return
        }
        if (autoPlay) {
            pendingAutoAdvanceSource = null
            pendingAutoAdvanceCrossfadeMs = 0L
            when (source) {
                TrackPlaySource.NEXT -> playbackManager?.setLoadingFlags(next = true, prev = false, play = false)
                TrackPlaySource.PREV -> playbackManager?.setLoadingFlags(next = false, prev = true, play = false)
                TrackPlaySource.PLAY -> playbackManager?.setLoadingFlags(next = false, prev = false, play = true)
            }
        }
        replenishmentJob?.cancel()
        replenishmentJob = scope.launch {
            isWaveLoading = true
            isFetchingYnison = true
            try {
                val sid = try {
                    repository.fetchYnisonWaveSessionId()
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    AppLogger.e("WaveManager", "Ошибка получения Ynison сессии: ${e.message}", e)
                    null
                }
                ynisonWaveSessionId = sid
                ynisonHost = repository.lastYnisonHost
                ynisonError = repository.lastYnisonError
                AppLogger.d("WaveManager", "Ynison Wave Session ID = $sid (host: $ynisonHost, error: $ynisonError)")

                var rotorResponse: RotorSessionResponse? = null
                if (!sid.isNullOrBlank()) {
                    try {
                        AppLogger.d("WaveManager", "Клонируем сессию Волны: $sid")
                        rotorResponse = repository.cloneRotorSession(sid)
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        AppLogger.e("WaveManager", "Ошибка клонирования Ynison сессии ($sid): ${e.message}, пробуем Rotor fallback...", e)
                    }
                }

                if (rotorResponse == null || rotorResponse.sequence.isEmpty()) {
                    AppLogger.d("WaveManager", "Ynison недоступен или пуст. Запрашиваем Rotor user:onyourwave...")
                    rotorResponse = repository.createRotorSession(listOf("user:onyourwave"))
                }

                val response = if (autoPlay) findUnplayedBatch(rotorResponse, rotorResponse.radioSessionId ?: sid) else rotorResponse
                if (restoredTrack != null && (!isWaveMode || currentWaveTrack?.id != restoredTrack.id)) {
                    clearPendingAdvanceAndResetLoading()
                    return@launch
                }
                waveRadioSessionId = response.radioSessionId ?: sid
                waveBatchId = response.batchId
                trackStartTimestamps.clear()
                trackPlayIds.clear()
                waveTracks.clear()
                wavePastTracks.clear()
                waveFutureTracks.clear()
                pendingWaveFeedbacks.clear()
                waveTrackBatchMap.clear()
                val parsedTracks = response.sequence.mapNotNull { it.track }.distinctBy { it.id }
                installInitialTracks(parsedTracks, restoredTrack)
                playbackManager?.onQueueUpdated()
                parsedTracks.forEach { t ->
                    response.batchId?.let { bId -> waveTrackBatchMap[t.id] = bId }
                }
                response.sequence.forEach { item ->
                    val t = item.track
                    if (item.liked && t != null) {
                        onTrackLiked?.invoke(t.id)
                    }
                }
                AppLogger.d("WaveManager", "Волна инициализирована! Загружено треков: ${waveTracks.size}, batchId: $waveBatchId")

                finishInitialBatchPlayback(autoPlay = autoPlay, source = source, restoredTrack = restoredTrack)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLogger.e("WaveManager", "Ошибка инициализации Волны: ${e.message}", e)
                onError?.invoke(if (looksLikeNetworkError(e)) NETWORK_ERROR_MESSAGE else "Ошибка инициализации Волны: ${e.message}")
                if (autoPlay || pendingAutoAdvanceSource != null) {
                    pendingAutoAdvanceSource = null
                    pendingAutoAdvanceCrossfadeMs = 0L
                    playbackManager?.resetLoadingFlags()
                }
            } finally {
                isFetchingYnison = false
                isWaveLoading = false
            }
        }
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
            startOurWaveBatch(
                title = title,
                seeds = seeds,
                autoPlay = autoPlay,
                source = source,
                restoredTrack = restoredTrack,
                anchorTrack = anchorTrack,
            )
            return
        }

        ourWaveAnchorTrack = null
        currentWaveTitle = title
        currentWaveSeeds = seeds
        effectiveWaveSource = null
        isWaveFallback = false
        recordThematicWave(title, seeds)

        try {
            val jsonStr = waveJson.encodeToString(ThematicWavePreset(title?.takeIf { it.isNotBlank() } ?: "Моя Волна", seeds))
            saveAppConfig(AppConfigKeys.LAST_WAVE_STYLE, jsonStr)
        } catch (e: Throwable) {
            AppLogger.e("WaveManager", "Ошибка сохранения последнего стиля волны: ${e.message}", e)
        }

        val token = getAccessToken()
        if (token.isBlank()) {
            if (ourWaveEngine != null) {
                startOurWaveBatch(
                    title = title ?: "Наша Волна",
                    seeds = listOf(OurWaveSeeds.PERSONAL),
                    autoPlay = autoPlay,
                    source = source,
                    restoredTrack = restoredTrack,
                )
            }
            return
        }

        if (autoPlay) {
            pendingAutoAdvanceSource = null
            pendingAutoAdvanceCrossfadeMs = 0L
            when (source) {
                TrackPlaySource.NEXT -> playbackManager?.setLoadingFlags(next = true, prev = false, play = false)
                TrackPlaySource.PREV -> playbackManager?.setLoadingFlags(next = false, prev = true, play = false)
                TrackPlaySource.PLAY -> playbackManager?.setLoadingFlags(next = false, prev = false, play = true)
            }
        }

        var fallbackToPersonal = false
        replenishmentJob?.cancel()
        replenishmentJob = scope.launch {
            isWaveLoading = true
            try {
                AppLogger.d("WaveManager", "Запуск тематической Волны '$title', seeds=$seeds")
                var initial = try {
                    repository.createRotorSession(seeds)
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    val isAuthOrPlusError = e.message?.contains("Яндекс Плюс", ignoreCase = true) == true
                    if (seeds.size > 1 && !isAuthOrPlusError) {
                        AppLogger.d("WaveManager", "Комбинация seeds=$seeds не сработала (${e.message}), пробуем базовый seed ${seeds.first()}")
                        repository.createRotorSession(listOf(seeds.first()))
                    } else {
                        throw e
                    }
                }
                var sid = initial.radioSessionId
                var response = if (autoPlay) findUnplayedBatch(initial, sid) else initial
                var parsedTracks = response.sequence.mapNotNull { it.track }.distinctBy { it.id }
                if (parsedTracks.isEmpty() && seeds.size > 1) {
                    initial = repository.createRotorSession(listOf(seeds.first()))
                    sid = initial.radioSessionId
                    response = if (autoPlay) findUnplayedBatch(initial, sid) else initial
                    parsedTracks = response.sequence.mapNotNull { it.track }.distinctBy { it.id }
                }
                if (parsedTracks.isEmpty()) {
                    throw IllegalStateException("Для волны не найдено доступных треков")
                }

                if (restoredTrack != null && (!isWaveMode || currentWaveTrack?.id != restoredTrack.id)) {
                    clearPendingAdvanceAndResetLoading()
                    return@launch
                }
                waveRadioSessionId = sid
                waveBatchId = response.batchId
                trackStartTimestamps.clear()
                trackPlayIds.clear()
                waveTracks.clear()
                wavePastTracks.clear()
                waveFutureTracks.clear()
                pendingWaveFeedbacks.clear()
                waveTrackBatchMap.clear()

                installInitialTracks(parsedTracks, restoredTrack)
                playbackManager?.onQueueUpdated()
                parsedTracks.forEach { t ->
                    response.batchId?.let { bId -> waveTrackBatchMap[t.id] = bId }
                }
                response.sequence.forEach { item ->
                    val t = item.track
                    if (item.liked && t != null) {
                        onTrackLiked?.invoke(t.id)
                    }
                }
                AppLogger.i("WaveManager", "Тематическая Волна запущена! Загружено треков: ${waveTracks.size}, radioSessionId: $waveRadioSessionId, batchId: $waveBatchId")

                finishInitialBatchPlayback(autoPlay = autoPlay, source = source, restoredTrack = restoredTrack)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLogger.e("WaveManager", "Ошибка запуска тематической Волны: ${e.message}", e)
                val waveName = title?.takeIf { it.isNotBlank() } ?: "выбранная волна"
                val reason = e.message?.takeIf { it.contains("Яндекс Плюс", ignoreCase = true) }
                    ?.let { " ($it)" } ?: ""
                onError?.invoke("Волна «$waveName» сейчас недоступна$reason. Включаем Мою Волну...")
                fallbackToPersonal = true
            } finally {
                isWaveLoading = false
                if (fallbackToPersonal) {
                    initializeWave(autoPlay = autoPlay, source = source, restoredTrack = restoredTrack)
                } else if ((autoPlay || pendingAutoAdvanceSource != null) && waveTracks.isEmpty()) {
                    pendingAutoAdvanceSource = null
                    pendingAutoAdvanceCrossfadeMs = 0L
                    playbackManager?.resetLoadingFlags()
                }
            }
        }
    }

    fun startAiPromptWave(
        prompt: String,
        autoPlay: Boolean = true,
        source: TrackPlaySource = TrackPlaySource.PLAY,
    ) {
        val coordinator = aiWaveCoordinator ?: run {
            onError?.invoke("ИИ-волна не инициализирована")
            return
        }
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty()) return

        replenishmentJob?.cancel()
        if (autoPlay) {
            playbackManager?.setLoadingFlags(next = false, prev = false, play = true)
        }
        replenishmentJob = scope.launch {
            isWaveLoading = true
            try {
                val planned = coordinator.planWaveFromPrompt(cleanPrompt)
                val ctx = planned.getOrElse { err ->
                    onError?.invoke(err.message ?: "Не удалось создать ИИ-волну")
                    if (autoPlay) playbackManager?.resetLoadingFlags()
                    return@launch
                }
                activeAiWaveContext = ctx
                val slug = "${currentTimeMillis()}"
                val aiSeed = OurWaveSeeds.aiSeed(slug)
                persistAiWaveContext(aiSeed, ctx)
                startOurWaveBatch(
                    title = ctx.title,
                    seeds = listOf(aiSeed),
                    autoPlay = autoPlay,
                    source = source,
                    restoredTrack = null,
                    anchorTrack = ctx.resolvedSeeds.firstOrNull(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e("WaveManager", "Ошибка запуска ИИ-волны: ${e.message}", e)
                onError?.invoke("Ошибка запуска ИИ-волны: ${e.message}")
                if (autoPlay) playbackManager?.resetLoadingFlags()
                isWaveLoading = false
            }
        }
    }

    fun startAiDailyWave(
        card: AiDailyWaveCard,
        autoPlay: Boolean = true,
        source: TrackPlaySource = TrackPlaySource.PLAY,
    ) {
        val coordinator = aiWaveCoordinator ?: return
        replenishmentJob?.cancel()
        if (autoPlay) {
            playbackManager?.setLoadingFlags(next = false, prev = false, play = true)
        }
        replenishmentJob = scope.launch {
            isWaveLoading = true
            try {
                val planned = coordinator.buildDailyCardSession(card)
                val ctx = planned.getOrElse { err ->
                    onError?.invoke(err.message ?: "Не удалось запустить ИИ-волну дня")
                    if (autoPlay) playbackManager?.resetLoadingFlags()
                    return@launch
                }
                activeAiWaveContext = ctx
                val slug = card.id.ifBlank { "${currentTimeMillis()}" }
                val aiSeed = OurWaveSeeds.aiSeed(slug)
                persistAiWaveContext(aiSeed, ctx)
                startOurWaveBatch(
                    title = ctx.title,
                    seeds = listOf(aiSeed),
                    autoPlay = autoPlay,
                    source = source,
                    restoredTrack = null,
                    anchorTrack = ctx.resolvedSeeds.firstOrNull(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e("WaveManager", "Ошибка запуска ИИ-волны дня: ${e.message}", e)
                onError?.invoke("Ошибка запуска ИИ-волны: ${e.message}")
                if (autoPlay) playbackManager?.resetLoadingFlags()
                isWaveLoading = false
            }
        }
    }

    fun startTasteSceneWave(
        scene: TasteSceneWave,
        seedTracks: List<FullTrackInfo>,
    ) {
        startOurWaveBatch(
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

    private fun startOurWaveBatch(
        title: String?,
        seeds: List<String>,
        autoPlay: Boolean,
        source: TrackPlaySource,
        restoredTrack: FullTrackInfo?,
        anchorTrack: FullTrackInfo? = null,
        sceneAnchorTracks: List<FullTrackInfo> = emptyList(),
        sceneFamilyId: Int = 0,
    ) {
        val engine = ourWaveEngine ?: return
        val isAiSeed = OurWaveSeeds.isAiWaveSeeds(seeds)
        val isSceneSeed = OurWaveSeeds.extractSceneMedoidSlot(seeds) != null
        if (!isAiSeed) {
            activeAiWaveContext = null
        } else if (activeAiWaveContext == null) {
            seeds.firstOrNull()?.let { seed ->
                activeAiWaveContext = restorePersistedAiWaveContext(seed)
            }
        }
        recentAiTimeline.clear()
        outcomesSinceLastAiRecovery = AI_RECOVERY_MIN_GAP
        val cleanTitle = title?.takeIf { it.isNotBlank() } ?: if (isAiSeed) "ИИ-волна" else "Наша Волна"
        currentWaveTitle = cleanTitle
        currentWaveSeeds = seeds
        effectiveWaveSource = null
        isWaveFallback = false
        ourWaveAnchorTrack = anchorTrack ?: ourWaveAnchorTrack?.takeIf {
            OurWaveSeeds.extractAnchorTrackId(seeds) == it.id
        } ?: restoredTrack
        if (isAiSeed || isSceneSeed) {
            // Эфемерный контекст сцены/запроса живёт в рамках сессии, не перезаписываем им LAST_WAVE_STYLE.
        } else if (!OurWaveSeeds.extractAnchorTrackId(seeds).isNullOrBlank()) {
            // Храним тематический стиль (кроме одноразового трека, если он без anchor при рестарте не загрузится — PERSONAL всегда подхватит)
            recordThematicWave(cleanTitle, seeds)
        } else {
            recordThematicWave(cleanTitle, seeds)
            try {
                val jsonStr = waveJson.encodeToString(ThematicWavePreset(cleanTitle, seeds))
                saveAppConfig(AppConfigKeys.LAST_WAVE_STYLE, jsonStr)
            } catch (_: Throwable) {}
        }

        if (autoPlay) {
            pendingAutoAdvanceSource = null
            pendingAutoAdvanceCrossfadeMs = 0L
            if (OurWaveSeeds.modeForSeeds(seeds) != OurWaveMode.OFFLINE) {
                // Ручной перезапуск Нашей Волны сразу перепроверяет YouTube (например, после включения внешнего VPN/прокси).
                onResetYouTubeAvailability?.invoke()
                engine.clearYouTubeFailureCaches()
            }
            when (source) {
                TrackPlaySource.NEXT -> playbackManager?.setLoadingFlags(next = true, prev = false, play = false)
                TrackPlaySource.PREV -> playbackManager?.setLoadingFlags(next = false, prev = true, play = false)
                TrackPlaySource.PLAY -> playbackManager?.setLoadingFlags(next = false, prev = false, play = true)
            }
        }

        replenishmentJob?.cancel()
        tailRebuildToken++
        activeTailRebuildHasAiRecovery = false
        activeTailRebuildPhase = null
        outcomesSinceLastAiRecovery = AI_RECOVERY_MIN_GAP
        lastAiRecoveryAtMs = 0L
        lastProxyRecoveryAtMs = 0L
        preLockedTrackId = null
        preLockedMoodAction = null
        sessionReinforcedTrackKeys.clear()
        ourWaveSessionMood.reset()
        sessionRepulsionRing.reset()
        microAiTasteModelStore?.resetSessionLearningWindow()
        remoteWaveCoordinator?.resetSessionEvents()
        waveTelemetryQueueStore?.startNewSession()
        dislikedDuringCurrentPlayTrackId = null
        val waveModeForSeed = OurWaveSeeds.modeForSeeds(seeds)
        val initialAnchors: List<Pair<FullTrackInfo, Int>> = when {
            sceneAnchorTracks.isNotEmpty() -> sceneAnchorTracks.take(2).map { it to sceneFamilyId }
            restoredTrack != null &&
                restoredTrack.artists.firstOrNull()?.name?.isNotBlank() == true &&
                (waveModeForSeed == OurWaveMode.PERSONAL || waveModeForSeed == OurWaveMode.TRACK) -> {
                val map = getArtistVectorMap()
                val rawArtist = restoredTrack.artists.firstOrNull()?.name.orEmpty()
                val slot = map?.resolveTrackSlots(restoredTrack.artists, rawArtist)?.primarySlot ?: -1
                val fam = if (slot >= 0 && map != null) map.familyId(slot) else 0
                listOf(restoredTrack to fam)
            }
            else -> emptyList()
        }
        for ((anc, ancFamilyId) in initialAnchors) {
            val dur = anc.durationMs.takeIf { it > 0L } ?: 210_000L
            ourWaveSessionMood.onTrackOutcome(
                track = anc,
                listenedMs = dur,
                durationMs = dur,
                completed = true,
                familyId = ancFamilyId,
            )
            remoteWaveCoordinator?.recordSessionEvent(
                track = anc,
                endReason = PlaybackEndReason.NATURAL_END,
                isForeground = true,
                listenedMs = dur,
                durationMs = dur,
                replays = 0,
                seekBack = 0,
                seekForward = 0,
                liked = false,
                manualPick = true,
                phase = WaveMoodPhase.LOCKED.name,
            )
        }
        lastEvaluatedOurWavePlayId = null
        ourWaveTraceLogger?.recordSessionStart(
            mode = OurWaveSeeds.modeForSeeds(seeds),
            seeds = seeds,
            anchor = (ourWaveAnchorTrack ?: restoredTrack)?.let { t ->
                val a = t.artists.firstOrNull()?.name?.trim().orEmpty()
                if (a.isNotEmpty()) "$a — ${t.title}" else t.title
            },
        )
        replenishmentJob = scope.launch {
            isWaveLoading = true
            try {
                val resolvedAnchor = ourWaveAnchorTrack ?: restoredTrack
                val result = engine.generateBatchWithMeta(
                    seeds = seeds,
                    anchorTrack = resolvedAnchor,
                    excludedIds = emptySet(),
                    recentPastTracks = wavePastTracks.toList(),
                    sessionMood = ourWaveSessionMood.snapshot(),
                    allowCalibrationAnchor = restoredTrack == null,
                    aiContext = activeAiWaveContext,
                    recentOutcomeTimeline = recentAiTimeline.toList(),
                )
                val generated = result.tracks
                recordBatchMoodFeedback(result)
                if (generated.isEmpty() && restoredTrack == null) {
                    val mode = OurWaveSeeds.modeForSeeds(seeds)
                    val msg = if (mode == OurWaveMode.OFFLINE) {
                        "Для офлайн-волны нет подходящих треков на диске"
                    } else {
                        result.fallbackReason?.takeIf { it.isNotBlank() }?.let {
                            "Не удалось подобрать треки для Нашей Волны: $it"
                        } ?: "Не удалось подобрать треки для Нашей Волны"
                    }
                    onError?.invoke(msg)
                    if (autoPlay || pendingAutoAdvanceSource != null) {
                        pendingAutoAdvanceSource = null
                        pendingAutoAdvanceCrossfadeMs = 0L
                        playbackManager?.resetLoadingFlags()
                    }
                    return@launch
                }
                val effectiveRestoredTrack = if (
                    restoredTrack != null &&
                    result.isFallback &&
                    result.effectiveSource == WaveEngineSource.OUR_OFFLINE &&
                    generated.isNotEmpty()
                ) {
                    val playableOffline = restoredTrack.id.startsWith("local:") ||
                        generated.any { PlaybackQueueManager.isSameTrack(it, restoredTrack.id) } ||
                        withContext(DispatcherIO) { playbackManager?.hasLocalFile(restoredTrack) == true }
                    if (playableOffline) restoredTrack else null
                } else {
                    restoredTrack
                }
                if (restoredTrack != null && (!isWaveMode || currentWaveTrack?.id != restoredTrack.id)) {
                    clearPendingAdvanceAndResetLoading()
                    return@launch
                }
                if (generated.isNotEmpty()) {
                    applyOurWaveSourceState(result, notifyOnInitialFallback = true)
                }
                waveRadioSessionId = null
                waveBatchId = null
                trackStartTimestamps.clear()
                trackPlayIds.clear()
                waveTracks.clear()
                wavePastTracks.clear()
                waveFutureTracks.clear()
                pendingWaveFeedbacks.clear()
                waveTrackBatchMap.clear()

                installInitialTracks(generated, effectiveRestoredTrack)
                if (restoredTrack != null && effectiveRestoredTrack == null && playbackManager?.isPlaying != true) {
                    waveTracks.firstOrNull()?.let { playbackManager?.setInitialTrack(it) }
                }
                playbackManager?.onQueueUpdated()
                AppLogger.i("WaveManager", "🌊 Наша Волна '$cleanTitle' запущена: ${waveTracks.size} треков")

                finishInitialBatchPlayback(autoPlay = autoPlay, source = source, restoredTrack = effectiveRestoredTrack)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e("WaveManager", "Ошибка запуска Нашей Волны: ${e.message}", e)
                onError?.invoke(if (looksLikeNetworkError(e)) NETWORK_ERROR_MESSAGE else "Ошибка запуска Нашей Волны: ${e.message}")
                if (autoPlay || pendingAutoAdvanceSource != null) {
                    pendingAutoAdvanceSource = null
                    pendingAutoAdvanceCrossfadeMs = 0L
                    playbackManager?.resetLoadingFlags()
                }
            } finally {
                isWaveLoading = false
            }
        }
    }

    internal fun shouldPreserveCurrentTailOverDegradedRecovery(
        currentTail: List<FullTrackInfo>,
        newTail: List<FullTrackInfo>,
    ): Boolean {
        val currentUnique = currentTail.mapNotNullTo(HashSet()) { track ->
            io.github.audiz.likes.normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
                .takeIf { it.isNotEmpty() }
        }.size
        if (currentUnique < 6) return false
        val newUnique = newTail.mapNotNullTo(HashSet()) { track ->
            io.github.audiz.likes.normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
                .takeIf { it.isNotEmpty() }
        }.size
        return newUnique < 4 || newUnique * 2 < currentUnique
    }

    internal fun shouldPreserveLiveYouTubeTailOnFallback(
        newBatchIsFallback: Boolean,
        currentlyOnFallback: Boolean,
        currentSource: WaveEngineSource?,
        effectiveSkipStreak: Int,
        remainingYouTubeTracks: Int,
    ): Boolean = newBatchIsFallback &&
        !currentlyOnFallback &&
        (currentSource == WaveEngineSource.OUR_YOUTUBE ||
            currentSource == WaveEngineSource.OUR_MICROAI ||
            currentSource == WaveEngineSource.OUR_SERVER) &&
        effectiveSkipStreak < 3 &&
        remainingYouTubeTracks >= 2

    private fun applyOurWaveSourceState(
        result: OurWaveBatchResult,
        notifyOnInitialFallback: Boolean = false,
    ) {
        val prevSource = effectiveWaveSource
        val wasFallback = isWaveFallback
        effectiveWaveSource = result.effectiveSource
        isWaveFallback = result.isFallback
        val modeTag = when (result.abTestEnabled) {
            true -> "A/B"
            false -> "только ИИ+"
            null -> "локально"
        }
        AppLogger.i(
            "WaveManager",
            "🌊 Источник волны: ${result.effectiveSource.compactBadgeLabel} (${result.effectiveSource.name}, режим=$modeTag, треков=${result.tracks.size})"
        )
        if (result.isFallback && (!wasFallback || prevSource != result.effectiveSource || notifyOnInitialFallback)) {
            val targetLabel = when (result.effectiveSource) {
                WaveEngineSource.OUR_DEEZER -> "Deezer"
                WaveEngineSource.OUR_SOUNDCLOUD -> "SoundCloud"
                WaveEngineSource.OUR_OFFLINE -> "диск"
                else -> result.effectiveSource.badgeLabel
            }
            val reason = result.fallbackReason?.takeIf { it.isNotBlank() }
            val message = if (reason != null) {
                "Наша Волна перешла на $targetLabel: $reason"
            } else {
                "Наша Волна перешла на $targetLabel: YouTube Music недоступен"
            }
            onError?.invoke(message)
        }
    }

    private fun replenishOurWaveAhead(finishedTrack: FullTrackInfo?, currentPlayingTrack: FullTrackInfo) {
        val engine = ourWaveEngine ?: return
        if (replenishmentJob?.isActive == true) return
        val seeds = currentWaveSeeds
        replenishmentJob = scope.launch {
            val retryDelaysMs = longArrayOf(5_000L, 15_000L)
            for (attempt in 0..retryDelaysMs.size) {
                try {
                    val excluded = buildSet {
                        addAll(waveTracks.map { it.id })
                        addAll(wavePastTracks.map { it.id })
                        finishedTrack?.let { add(it.id) }
                        add(currentPlayingTrack.id)
                    }
                    val result = engine.generateBatchWithMeta(
                        seeds = seeds,
                        anchorTrack = ourWaveAnchorTrack ?: currentPlayingTrack,
                        excludedIds = excluded,
                        recentPastTracks = wavePastTracks.toList() + listOfNotNull(finishedTrack, currentPlayingTrack),
                        sessionMood = ourWaveSessionMood.snapshot(),
                        batchSize = 14,
                        aiContext = activeAiWaveContext,
                        recentOutcomeTimeline = recentAiTimeline.toList(),
                        isBackgroundPrefetch = true,
                    )
                    val batch = result.tracks
                    if (!isWaveMode || currentWaveSeeds != seeds) return@launch
                    recordBatchMoodFeedback(result)
                    if (batch.isNotEmpty()) {
                        applyOurWaveSourceState(result)
                        val existing = waveTracks.mapTo(HashSet()) { it.id }
                        val unique = batch.filter { it.id !in existing }
                        waveTracks.addAll(unique)
                        playbackManager?.onQueueUpdated()
                        return@launch
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.w("WaveManager", "Ошибка фонового пополнения Нашей Волны: ${e.message}")
                }
                val remainingAhead = waveTracks.size - (waveCurrentIndex + 1)
                if (!isWaveMode || currentWaveSeeds != seeds || remainingAhead > 2 || attempt >= retryDelaysMs.size) {
                    return@launch
                }
                val delayMs = retryDelaysMs[attempt]
                AppLogger.d("WaveManager", "🌊 Волна: повторная попытка фонового пополнения через ${delayMs / 1000}с (осталось треков: $remainingAhead)")
                delay(delayMs)
                if (!isWaveMode || currentWaveSeeds != seeds) return@launch
            }
        }
    }

    private fun isAiRecoveryReadyByCooldown(): Boolean {
        val now = currentTimeMillis()
        // Regular OurWave switches taste clusters deterministically without LLM latency/hallucinations;
        // AI skip-recovery only refines explicit prompt-based AI waves.
        return activeAiWaveContext != null &&
            outcomesSinceLastAiRecovery >= AI_RECOVERY_MIN_GAP &&
            (lastAiRecoveryAtMs == 0L || now - lastAiRecoveryAtMs >= AI_RECOVERY_COOLDOWN_MS) &&
            aiWaveCoordinator?.isSkipRecoveryReady() == true
    }

    private fun recordBatchMoodFeedback(result: OurWaveBatchResult) {
        ourWaveSessionMood.registerBatchOrigins(result.trackOriginSeeds)
        if (result.anchorOriginSeedKeys.isNotEmpty()) {
            ourWaveSessionMood.recordActiveAnchorOrigins(result.anchorOriginSeedKeys)
        }
        ourWaveSessionMood.recordExploredClusters(result.exploredClusterKeys, result.totalAvailableClusters)
        result.tracks.forEachIndexed { idx, track ->
            val normId = normalizeCanonicalTrackId(track.id)
            if (normId.isNotEmpty()) {
                batchMetaByTrackId[normId] = WaveQueuedTrackMeta(
                    batchId = result.batchId,
                    batchPos = idx,
                    traceItem = result.traceItemsByTrackId[normId],
                    source = result.effectiveSource.name,
                    abTest = result.abTestEnabled,
                    switchbackExp = result.switchbackExp,
                    switchbackArm = result.switchbackArm,
                    switchbackBlockId = result.switchbackBlockId,
                    batchPhase = result.batchPhase,
                    batchShiftRatio = result.batchShiftRatio,
                    remoteModelVersion = result.remoteModelVersion,
                )
            }
        }
        while (batchMetaByTrackId.size > MAX_SESSION_REINFORCED_KEYS) {
            val it = batchMetaByTrackId.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }

    internal fun captureWaveTrackStartSnapshot(
        trackId: String,
        freshBeforePlay: Float?,
        artistWeightBeforePlay: Float?,
        isLikedBeforePlay: Boolean,
        isSoftLikedBeforePlay: Boolean,
    ) {
        if (!isWaveMode || !isOurWaveActive) return
        val normId = normalizeCanonicalTrackId(trackId)
        val meta = if (normId.isNotEmpty()) batchMetaByTrackId[normId] else null
        val snap = ourWaveSessionMood.snapshot()
        val current = currentWaveTrack?.takeIf { PlaybackQueueManager.isSameTrack(it, trackId) }
        val primaryArtist = current?.artists?.firstOrNull()?.name
            ?.let { io.github.audiz.likes.normalizeTrackTastePart(it) }
            .orEmpty()
        val cooledByRecentWindow = primaryArtist.isNotEmpty() && wavePastTracks.takeLast(6).any { past ->
            io.github.audiz.likes.normalizeTrackTastePart(past.artists.firstOrNull()?.name.orEmpty()) == primaryArtist
        }
        val mode = OurWaveSeeds.modeForSeeds(currentWaveSeeds)
        val rawArtistWeight = artistWeightBeforePlay ?: 0f
        val artistAffinity = tanh((rawArtistWeight / 3.0f).toDouble()).toFloat()
        val matchArtistKey = current?.artists?.firstOrNull()?.name
            ?.let(ArtistNameNormalizer::normalizeArtistMatchKey)
            .orEmpty()
        val vectorMap = getArtistVectorMap()
        val artistSlot = if (vectorMap != null && current != null) {
            vectorMap.resolveTrackSlots(current.artists, current.artists.firstOrNull()?.name.orEmpty())?.primarySlot ?: -1
        } else {
            -1
        }
        val focusedArtistRaw = activeAiWaveContext?.takeIf {
            mode == OurWaveMode.AI_PROMPT &&
                io.github.audiz.wave.ai.AiWavePromptBuilder.isStrictSingleArtistPrompt(it.prompt)
        }?.resolvedSeeds
            ?.mapNotNull { it.artists.firstOrNull()?.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
            ?.groupingBy { io.github.audiz.likes.normalizeTrackTastePart(it) }
            ?.eachCount()
            ?.maxByOrNull { it.value }
            ?.key
            ?.takeIf { it.isNotEmpty() }
        val isFocused = focusedArtistRaw != null && primaryArtist == focusedArtistRaw

        val frozenFromBatch = meta?.traceItem?.takeIf {
            it.frozenFeatures?.size == 16 && it.priorScore != null && it.personalOffset != null
        }
        val computedBreakdown = if (frozenFromBatch == null && current != null && microAiTasteModelStore != null) {
            val store = microAiTasteModelStore!!
            val agg = store.snapshotAggregated()
            val clusters = store.clustersFor(
                map = vectorMap,
                likesVersion = getLikedTracksVersion(),
                getLikes = getLikedTracksSnapshot,
                hiddenVersion = getHiddenArtistsVersion(),
                getHiddenArtists = getHiddenArtistsSnapshot,
            )
            val timeCtx = LocalTimeContext.fromEpochMs(currentTimeMillis(), localTimezoneOffsetMs())
            val recentNames = wavePastTracks.takeLast(6).mapNotNull { it.artists.firstOrNull()?.name }
            val seedAnchorTracks = when (mode) {
                OurWaveMode.TRACK -> listOfNotNull(ourWaveAnchorTrack)
                OurWaveMode.AI_PROMPT -> activeAiWaveContext?.resolvedSeeds.orEmpty()
                else -> emptyList()
            }
            val rankingCtx = MicroAiRankingContext.build(
                map = vectorMap,
                aggregated = agg,
                clusters = clusters,
                sessionMood = snap,
                repulsionRing = sessionRepulsionRing,
                similarityGraph = getSimilarityGraphSnapshot(),
                mode = mode,
                focusedArtist = focusedArtistRaw,
                recentArtistNames = recentNames,
                timeContext = timeCtx,
                seedAnchorTracks = seedAnchorTracks,
                resolveTrackVector = remoteWaveCoordinator?.let { rc -> { id -> rc.trackVectorFor(id) } },
            )
            val originSeed = ourWaveSessionMood.originSeedFor(current.id)
            val isAnchorOrigin = snap.phase == WaveMoodPhase.LOCKED &&
                originSeed != null &&
                (snap.positiveAnchors.any { anchor ->
                    val ancNorm = normalizeCanonicalTrackId(anchor.id)
                    ancNorm.isNotEmpty() && ancNorm == originSeed
                } || (originSeed.startsWith("anchor:") && vectorMap != null && snap.positiveAnchors.any { anchor ->
                    val slot = vectorMap.resolveTrackSlots(anchor.artists, anchor.artists.firstOrNull()?.name.orEmpty())?.primarySlot
                    slot != null && originSeed == "anchor:$slot"
                }))
            MicroAiRanker.scoreCandidate(
                track = current,
                context = rankingCtx,
                rawArtistWeight = rawArtistWeight,
                freshnessAdjustment = freshBeforePlay ?: 0f,
                isAnchorOrigin = isAnchorOrigin,
                isLiked = isLikedBeforePlay,
                isSoftLiked = isSoftLikedBeforePlay,
            )
        } else {
            null
        }
        val effectiveFeatures = frozenFromBatch?.frozenFeatures?.toFloatArray() ?: computedBreakdown?.features
        val effectivePriorScore = frozenFromBatch?.priorScore ?: computedBreakdown?.priorScore
        val effectivePersonalOffset = frozenFromBatch?.personalOffset ?: computedBreakdown?.personalOffset
        val effectiveLogit = if (effectivePriorScore != null && effectivePersonalOffset != null) {
            effectivePriorScore + effectivePersonalOffset
        } else {
            computedBreakdown?.logit
        }
        activeWaveStartSnapshot = ActiveWaveTrackStartSnapshot(
            trackId = trackId,
            batchId = meta?.batchId,
            queuePos = meta?.batchPos ?: waveCurrentIndex,
            phaseAtStart = snap.phase,
            confidenceAtStart = snap.moodConfidence,
            propensity = meta?.traceItem?.propensity ?: 1f,
            explored = meta?.traceItem?.explored ?: false,
            freshBeforePlay = freshBeforePlay,
            artistWeightBeforePlay = artistWeightBeforePlay,
            isLikedBeforePlay = isLikedBeforePlay,
            isSoftLikedBeforePlay = isSoftLikedBeforePlay,
            sessionArtistCooldownBeforePlay = cooledByRecentWindow,
            scoreBreakdown = meta?.traceItem,
            source = meta?.source ?: effectiveWaveSource?.name,
            abTest = meta?.abTest,
            switchbackExp = meta?.switchbackExp,
            switchbackArm = meta?.switchbackArm,
            switchbackBlockId = meta?.switchbackBlockId,
            microAiLogit = effectiveLogit,
            microAiFeatures = effectiveFeatures,
            microAiMode = mode,
            microAiArtistKey = matchArtistKey,
            microAiArtistSlot = artistSlot,
            microAiArtistAffinity = artistAffinity,
            microAiFocusedArtist = isFocused,
            priorScore = effectivePriorScore,
            personalOffset = effectivePersonalOffset,
            acousticOffset = meta?.traceItem?.acousticOffset,
            reasonCode = meta?.traceItem?.reasonCode
                ?: OurWaveRanker.mapHookSourceToReasonCode(meta?.traceItem?.hookSource),
            itemVerifyToken = meta?.traceItem?.itemVerifyToken,
            frozenPhase = if (frozenFromBatch != null) meta.batchPhase else null,
            frozenShiftRatio = if (frozenFromBatch != null) meta.batchShiftRatio else null,
            remoteModelVersion = meta?.remoteModelVersion,
        )
        likedDuringCurrentPlayTrackId = null
        dislikedDuringCurrentPlayTrackId = null
    }

    override fun onWaveTrackListenMilestone(trackId: String, listenedMs: Long, durationMs: Long) {
        if (!isWaveMode || !isOurWaveActive) return
        val current = currentWaveTrack ?: return
        if (!PlaybackQueueManager.isSameTrack(current, trackId)) return
        if (preLockedTrackId == current.id) return
        val currentPhase = ourWaveSessionMood.phase
        if (currentPhase != WaveMoodPhase.EXPLORING && currentPhase != WaveMoodPhase.SHIFTING) return
        preLockedTrackId = current.id
        val interaction = playbackManager?.currentTrackInteractionSnapshot()
        val moodAction = evaluateOurWaveOutcome(
            track = current,
            listenedMs = listenedMs,
            durationMs = durationMs,
            completed = false,
            endReason = PlaybackEndReason.NATURAL_END,
            seekBackCount = interaction?.seekBackCount ?: 0,
            seekForwardCount = interaction?.seekForwardCount ?: 0,
            replayCount = interaction?.replayCount ?: 0,
            isForeground = interaction?.isForeground ?: true,
            consumeStartSnapshot = false,
            updateSessionMood = true,
            trainMicroAiAndLogMl = false,
            recordOutcomeTrace = false,
        )
        if (moodAction.shouldRebuildTail) {
            // Tail rebuild runs now while the track is still playing; prevent a duplicate rebuild at 100% completion.
            preLockedMoodAction = moodAction.copy(shouldRebuildTail = false)
            rebuildOurWaveTail(
                triggerTrack = current,
                currentPlayingTrack = current,
                reason = moodAction.reason ?: "вайб пойман заранее",
            )
        } else {
            preLockedMoodAction = moodAction
        }
    }

    private fun rebuildOurWaveTail(
        triggerTrack: FullTrackInfo?,
        currentPlayingTrack: FullTrackInfo,
        reason: String?,
        triggeredSkipStreak: Int = 0,
        isProxyRecovery: Boolean = false,
    ) {
        val engine = ourWaveEngine ?: return
        val seeds = currentWaveSeeds
        if (!OurWaveSeeds.isOurWaveSeeds(seeds)) return
        var capturedPositiveGen = ourWaveSessionMood.positiveMoodGeneration
        var capturedSnapshot = ourWaveSessionMood.snapshot()
        val effectiveSkipStreak = maxOf(triggeredSkipStreak, ourWaveSessionMood.totalSkipStreak)
        val shouldTryAiRecovery = effectiveSkipStreak >= 3 && isAiRecoveryReadyByCooldown()
        val timelineSnapshot = recentAiTimeline.toList()
        val myToken = ++tailRebuildToken
        activeTailRebuildHasAiRecovery = shouldTryAiRecovery
        activeTailRebuildPhase = capturedSnapshot.phase
        replenishmentJob?.cancel()
        replenishmentJob = scope.launch {
            try {
                var aiRecoverySeeds: List<FullTrackInfo> = emptyList()
                if (shouldTryAiRecovery) {
                    outcomesSinceLastAiRecovery = 0
                    lastAiRecoveryAtMs = currentTimeMillis()
                    val recovery = aiWaveCoordinator?.recoverAfterSkipStreak(
                        timeline = timelineSnapshot,
                        aiContext = activeAiWaveContext,
                        cooledArtists = capturedSnapshot.cooledArtists,
                    )
                    if (recovery != null &&
                        isWaveMode &&
                        currentWaveSeeds == seeds &&
                        ourWaveSessionMood.positiveMoodGeneration == capturedPositiveGen &&
                        ourWaveSessionMood.phase == capturedSnapshot.phase
                    ) {
                        ourWaveSessionMood.applyAiRecovery(
                            avoidGenres = recovery.avoidGenres,
                            switchCluster = recovery.strategy == AiRecoveryStrategy.SWITCH_CLUSTER,
                        )
                        capturedPositiveGen = ourWaveSessionMood.positiveMoodGeneration
                        capturedSnapshot = ourWaveSessionMood.snapshot()
                        aiRecoverySeeds = recovery.resolvedSeeds
                        activeAiWaveContext?.let { ctx ->
                            val mergedSeeds = (recovery.resolvedSeeds + ctx.resolvedSeeds)
                                .distinctBy { it.id }
                                .take(6)
                            val updatedCtx = if (ctx.prompt.isNotBlank()) {
                                // Для целевой ИИ-волны не перезатираем исходный vibeNote и avoidGenres,
                                // обновляем только сиды с сохранением исходных якорей.
                                ctx.copy(resolvedSeeds = mergedSeeds)
                            } else if (recovery.targetVibe.isNotBlank()) {
                                ctx.copy(
                                    plan = ctx.plan.copy(
                                        vibeNote = recovery.targetVibe,
                                        avoidGenres = (ctx.plan.avoidGenres + recovery.avoidGenres).distinct(),
                                    ),
                                    resolvedSeeds = recovery.resolvedSeeds.ifEmpty { ctx.resolvedSeeds },
                                )
                            } else {
                                null
                            }
                            if (updatedCtx != null) {
                                activeAiWaveContext = updatedCtx
                                seeds.firstOrNull()?.let { persistAiWaveContext(it, updatedCtx) }
                            }
                        }
                    }
                }
                val playedSoFar = waveTracks.take((waveCurrentIndex + 1).coerceAtMost(waveTracks.size))
                val excluded = buildSet {
                    addAll(playedSoFar.map { it.id })
                    addAll(wavePastTracks.map { it.id })
                    triggerTrack?.let { add(it.id) }
                    add(currentPlayingTrack.id)
                }
                val result = engine.generateBatchWithMeta(
                    seeds = seeds,
                    anchorTrack = ourWaveAnchorTrack ?: currentPlayingTrack,
                    excludedIds = excluded,
                    recentPastTracks = wavePastTracks.toList() + listOfNotNull(triggerTrack, currentPlayingTrack),
                    sessionMood = capturedSnapshot,
                    batchSize = 16,
                    aiContext = activeAiWaveContext,
                    aiRecoverySeeds = aiRecoverySeeds,
                    recentOutcomeTimeline = recentAiTimeline.toList(),
                )
                if (!isWaveMode || currentWaveSeeds != seeds) return@launch
                if (ourWaveSessionMood.positiveMoodGeneration != capturedPositiveGen ||
                    ourWaveSessionMood.phase != capturedSnapshot.phase
                ) {
                    // За время сетевого запроса пользователь дал позитивный отклик или сменил фазу — не перезаписываем хвост.
                    return@launch
                }
                recordBatchMoodFeedback(result)
                if (result.tracks.isNotEmpty()) {
                    val keepCount = (waveCurrentIndex + 1).coerceIn(0, waveTracks.size)
                    val remainingYouTubeCount = waveTracks.drop(keepCount).count {
                        io.github.audiz.external.isYouTubeTrackId(it.id)
                    }
                    if (shouldPreserveLiveYouTubeTailOnFallback(
                            newBatchIsFallback = result.isFallback,
                            currentlyOnFallback = isWaveFallback,
                            currentSource = effectiveWaveSource,
                            effectiveSkipStreak = effectiveSkipStreak,
                            remainingYouTubeTracks = remainingYouTubeCount,
                        )
                    ) {
                        AppLogger.i(
                            "WaveManager",
                            "🌊 Наша Волна: сохраняем текущий YouTube-хвост ($remainingYouTubeCount треков) вместо временного fallback на ${result.effectiveSource}"
                        )
                        return@launch
                    }
                    val keptAndPastIds = buildSet {
                        waveTracks.take(keepCount).forEach { add(it.id) }
                        wavePastTracks.forEach { add(it.id) }
                    }
                    val freshTail = result.tracks.filter { it.id !in keptAndPastIds }
                    if (isProxyRecovery && shouldPreserveCurrentTailOverDegradedRecovery(waveTracks.drop(keepCount), freshTail)) {
                        AppLogger.i(
                            "WaveManager",
                            "🌊 Наша Волна: сохраняем текущий хвост вместо менее разнообразного восстановления (${freshTail.size} треков)"
                        )
                        return@launch
                    }
                    if (freshTail.isNotEmpty()) {
                        applyOurWaveSourceState(result)
                        while (waveTracks.size > keepCount) {
                            waveTracks.removeAt(waveTracks.lastIndex)
                        }
                        waveTracks.addAll(freshTail)
                        playbackManager?.onQueueUpdated()
                        AppLogger.i(
                            "WaveManager",
                            "🌊 Наша Волна: хвост обновлён (${freshTail.size} треков, фаза=${capturedSnapshot.phase}${reason?.let { ", $it" }.orEmpty()})"
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w("WaveManager", "Ошибка пересборки хвоста Нашей Волны: ${e.message}")
            } finally {
                if (tailRebuildToken == myToken) {
                    activeTailRebuildHasAiRecovery = false
                    activeTailRebuildPhase = null
                }
            }
        }
    }

    private fun dropOriginSeedFromTail(originSeedId: String) {
        val start = (waveCurrentIndex + 1).coerceAtMost(waveTracks.size)
        if (start >= waveTracks.size) return
        var removed = 0
        for (i in waveTracks.lastIndex downTo start) {
            if (ourWaveSessionMood.originSeedFor(waveTracks[i].id) == originSeedId) {
                waveTracks.removeAt(i)
                removed++
            }
        }
        if (removed > 0) {
            playbackManager?.onQueueUpdated()
            AppLogger.d("WaveManager", "🌊 Наша Волна: из хвоста убрано $removed треков кластера $originSeedId")
        }
    }

    private fun pruneRejectedTracksFromTail(dropRejectedSeeds: Boolean) {
        val start = (waveCurrentIndex + 1).coerceAtMost(waveTracks.size)
        if (start >= waveTracks.size) return
        val snap = ourWaveSessionMood.snapshot()
        val cooledArtists = snap.cooledArtists
        val rejectedSeeds = if (dropRejectedSeeds) snap.rejectedSeedIds else emptySet()
        if (cooledArtists.isEmpty() && rejectedSeeds.isEmpty()) return
        var removed = 0
        for (i in waveTracks.lastIndex downTo start) {
            val candidate = waveTracks[i]
            val primaryArtist = candidate.artists.firstOrNull()?.name
                ?.let { io.github.audiz.likes.normalizeTrackTastePart(it) }
                .orEmpty()
            val isCooledArtist = primaryArtist.isNotEmpty() && primaryArtist in cooledArtists
            val isRejectedSeed = rejectedSeeds.isNotEmpty() &&
                ourWaveSessionMood.originSeedFor(candidate.id)?.let { it in rejectedSeeds } == true
            if (isCooledArtist || isRejectedSeed) {
                waveTracks.removeAt(i)
                removed++
            }
        }
        if (removed > 0) {
            playbackManager?.onQueueUpdated()
            AppLogger.d("WaveManager", "🌊 Наша Волна: из хвоста убрано $removed отклонённых треков")
        }
    }

    private fun pruneVectorTwinsFromTail(
        skippedSlot: Int,
        skippedArtistKey: String,
        skippedTrackId: String? = null,
    ) {
        val map = getArtistVectorMap()
        val skippedVec = skippedTrackId?.let { remoteWaveCoordinator?.trackVectorFor(it) }
        if (map == null && skippedArtistKey.isBlank() && skippedVec == null) return
        val start = (waveCurrentIndex + 1).coerceAtMost(waveTracks.size)
        if (start >= waveTracks.size) return
        val protectedSlots = HashSet<Int>()
        val protectedKeys = HashSet<String>()
        for (anc in ourWaveSessionMood.snapshot().positiveAnchors) {
            val ancRaw = anc.artists.firstOrNull()?.name.orEmpty()
            val ancKey = ArtistNameNormalizer.normalizeArtistMatchKey(ancRaw)
            if (ancKey.isNotEmpty()) protectedKeys.add(ancKey)
            map?.resolveTrackSlots(anc.artists, ancRaw)?.primarySlot?.takeIf { it >= 0 }?.let { protectedSlots.add(it) }
        }
        val trackTwinThreshold = map?.thresholds?.twin ?: 0.88f
        var removed = 0
        for (i in waveTracks.lastIndex downTo start) {
            val cand = waveTracks[i]
            val rawName = cand.artists.firstOrNull()?.name.orEmpty()
            val allNames = if (cand.artists.size > 1) cand.artists.map { it.name } else emptyList()
            val candSlots = map?.resolveTrackSlots(cand.artists, rawName)
            val candKey = ArtistNameNormalizer.normalizeArtistMatchKey(rawName)
            val isExactSkip = skippedArtistKey.isNotBlank() && (
                candKey == ArtistNameNormalizer.normalizeArtistMatchKey(skippedArtistKey) ||
                    allNames.any { ArtistNameNormalizer.normalizeArtistMatchKey(it) == ArtistNameNormalizer.normalizeArtistMatchKey(skippedArtistKey) }
                )
            if (!isExactSkip && isTrackCurrentlyLiked(cand)) continue
            val isProtected = (candSlots != null && candSlots.primarySlot in protectedSlots) ||
                (candKey.isNotEmpty() && candKey in protectedKeys)
            val isTrackVectorTwin = if (!isProtected && skippedVec != null) {
                val candVec = remoteWaveCoordinator?.trackVectorFor(cand.id)
                candVec != null && dotProduct(skippedVec, candVec) >= trackTwinThreshold
            } else {
                false
            }
            if (isTrackVectorTwin || sessionRepulsionRing.isImmediateTwinOf(
                    map = map,
                    skippedSlot = skippedSlot,
                    skippedArtistKey = skippedArtistKey,
                    candidateSlots = candSlots,
                    candidateArtistKey = rawName,
                    candidateAllArtistKeys = allNames,
                    protectedSlots = protectedSlots,
                    protectedArtistKeys = protectedKeys,
                )
            ) {
                waveTracks.removeAt(i)
                removed++
            }
        }
        if (removed > 0) {
            playbackManager?.onQueueUpdated()
            AppLogger.d("WaveManager", "🌊 Волна: из хвоста убрано $removed близких треков")
        }
    }

    private fun boostSimilarTracksInTail(likedTrack: FullTrackInfo) {
        val likedVec = remoteWaveCoordinator?.trackVectorFor(likedTrack.id) ?: return
        val start = (waveCurrentIndex + 2).coerceAtMost(waveTracks.size)
        if (start >= waveTracks.size) return
        val subgenreThreshold = getArtistVectorMap()?.thresholds?.subgenre ?: 0.72f
        val scored = ArrayList<Pair<Int, Float>>()
        for (i in start until waveTracks.size) {
            val candVec = remoteWaveCoordinator?.trackVectorFor(waveTracks[i].id) ?: continue
            val sim = dotProduct(likedVec, candVec)
            if (sim >= subgenreThreshold) {
                scored.add(i to sim)
            }
        }
        if (scored.isEmpty()) return
        val bestIndices = scored.sortedByDescending { it.second }.take(2).map { it.first }.sortedDescending()
        val promoted = ArrayList<FullTrackInfo>(bestIndices.size)
        for (idx in bestIndices) {
            promoted.add(waveTracks.removeAt(idx))
        }
        val insertAt = (waveCurrentIndex + 1).coerceAtMost(waveTracks.size)
        for (track in promoted) {
            waveTracks.add(insertAt, track)
        }
        playbackManager?.onQueueUpdated()
    }

    private fun dotProduct(a: FloatArray, b: FloatArray): Float {
        val len = minOf(a.size, b.size)
        var acc = 0f
        for (i in 0 until len) {
            acc += a[i] * b[i]
        }
        return acc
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

    /**
     * Pure in-session mood rejection ("Не в настроение сейчас"): adds artist to SessionRepulsionRing,
     * prunes local twins from upcoming wave tail and skips forward WITHOUT penalizing long-term taste.
     */
    fun markTrackNotInMoodNow(track: FullTrackInfo) {
        if (!canMarkTrackNotInMoodNow(track)) return
        val isStillCurrent = playbackManager?.isPlayingUpNextTrack != true &&
            currentWaveTrack?.let { PlaybackQueueManager.isSameTrack(it, track.id) } == true
        val rawArtist = track.artists.firstOrNull()?.name.orEmpty()
        val artistKey = ArtistNameNormalizer.normalizeArtistMatchKey(rawArtist)
        val map = getArtistVectorMap()
        val artistSlot = map?.resolveTrackSlots(track.artists, rawArtist)?.primarySlot ?: -1

        sessionRepulsionRing.recordSkip(
            artistKey = artistKey,
            artistSlot = artistSlot,
            artistAffinity = 0f,
            explicitNotInMood = true,
        )
        microAiTasteModelStore?.resetAutoplayStreak()

        val snapBefore = ourWaveSessionMood.snapshot()
        val famId = if (artistSlot >= 0 && map != null) map.familyId(artistSlot) else 0
        val action = ourWaveSessionMood.onNotInMood(track, familyId = famId)
        pruneVectorTwinsFromTail(artistSlot, artistKey, track.id)
        pruneRejectedTracksFromTail(dropRejectedSeeds = true)
        val interactionForRemote = playbackManager?.currentTrackInteractionSnapshot()
        remoteWaveCoordinator?.recordSessionEvent(
            track = track,
            endReason = PlaybackEndReason.NOT_IN_MOOD,
            isForeground = interactionForRemote?.isForeground ?: true,
            listenedMs = interactionForRemote?.listenedMs ?: 0L,
            durationMs = track.durationMs,
            replays = interactionForRemote?.replayCount ?: 0,
            seekBack = interactionForRemote?.seekBackCount ?: 0,
            seekForward = interactionForRemote?.seekForwardCount ?: 0,
            liked = false,
            notInMood = true,
            phase = ourWaveSessionMood.phase.name,
        )
        if (!isStillCurrent) {
            val start = (waveCurrentIndex + 1).coerceAtMost(waveTracks.size)
            for (i in waveTracks.lastIndex downTo start) {
                if (PlaybackQueueManager.isSameTrack(waveTracks[i], track.id)) {
                    waveTracks.removeAt(i)
                }
            }
            playbackManager?.onQueueUpdated()
        }

        if (isStillCurrent) {
            val interaction = playbackManager?.currentTrackInteractionSnapshot()
            val startSnap = activeWaveStartSnapshot?.takeIf { PlaybackQueueManager.isSameTrack(track, it.trackId) }
            recordWaveTelemetryOutcome(
                track = track,
                startSnap = startSnap,
                snapBefore = snapBefore,
                listenedMs = interaction?.listenedMs ?: 0L,
                durationMs = track.durationMs,
                endReason = "NOT_IN_MOOD",
                verdict = "SKIP",
                liked = false,
                disliked = false,
                notInMood = true,
                isForeground = interaction?.isForeground ?: true,
                seekBack = interaction?.seekBackCount ?: 0,
                seekForward = interaction?.seekForwardCount ?: 0,
                replays = interaction?.replayCount ?: 0,
            )
            recordOurWaveOutcomeTrace(
                track = track,
                listenedMs = interaction?.listenedMs ?: 0L,
                durationMs = track.durationMs,
                completed = false,
                liked = false,
                verdict = "NOT_IN_MOOD",
                endReason = PlaybackEndReason.NOT_IN_MOOD.name,
                isForeground = interaction?.isForeground ?: true,
                seekBackCount = interaction?.seekBackCount ?: 0,
                seekForwardCount = interaction?.seekForwardCount ?: 0,
                replayCount = interaction?.replayCount ?: 0,
                phaseBefore = snapBefore.phase,
                confBefore = snapBefore.moodConfidence,
                action = action,
                consumeStartSnapshot = true,
                recordMlOutcome = true,
            )
            if (preLockedTrackId == track.id) {
                preLockedTrackId = null
                preLockedMoodAction = null
            }
            if (likedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(track, it) } == true) {
                likedDuringCurrentPlayTrackId = null
            }
            if (dislikedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(track, it) } == true) {
                dislikedDuringCurrentPlayTrackId = null
            }
            if (wavePastTracks.lastOrNull()?.id != track.id) {
                wavePastTracks.add(track)
                if (wavePastTracks.size > MAX_WAVE_PAST_TRACKS) {
                    wavePastTracks.removeAt(0)
                }
            }
            waveFutureTracks.clear()
            val nextIndex = recommendedIndex(waveCurrentIndex + 1, track.id)
            // Flush NOT_IN_MOOD before track switch so PlaybackManager does not emit a USER_SKIP penalty
            // into TrackPlayStatsStore / RecentPlaybackHistory, and stop audio immediately if tail is empty.
            playbackManager?.flushNotInMoodOutcome(track.id, stopAudio = nextIndex == null)
            if (nextIndex != null) {
                playWaveTrackInternal(nextIndex, TrackPlaySource.NEXT, 0L, triggerReplenish = false)
                val nextTrack = waveTracks[waveCurrentIndex]
                if (action.shouldRebuildTail) {
                    rebuildOurWaveTail(
                        triggerTrack = track,
                        currentPlayingTrack = nextTrack,
                        reason = action.reason ?: "не в настроение сейчас",
                    )
                } else {
                    val remainingAhead = waveTracks.size - (waveCurrentIndex + 1)
                    if (remainingAhead <= 4) {
                        replenishOurWaveAhead(track, nextTrack)
                    }
                }
            } else {
                loadNextOurWaveBatch(track, crossfadeMs = 0L, source = TrackPlaySource.NEXT)
            }
        } else if (action.shouldRebuildTail) {
            val current = currentWaveTrack ?: track
            rebuildOurWaveTail(track, current, action.reason ?: "не в настроение сейчас")
        }
    }

    private fun appendAiTimeline(track: FullTrackInfo, verdict: AiTimelineVerdict) {
        val artist = track.artists.joinToString(", ") { it.name }.trim()
        recentAiTimeline.addLast(
            AiTimelineEntry(
                trackId = track.id,
                artist = artist,
                title = track.title.trim(),
                verdict = verdict,
            )
        )
        while (recentAiTimeline.size > MAX_AI_TIMELINE_ENTRIES) {
            recentAiTimeline.removeFirst()
        }
        outcomesSinceLastAiRecovery++
    }

    fun onOurWaveTrackLikeChanged(track: FullTrackInfo, liked: Boolean) {
        val isCurrent = currentWaveTrack?.let { PlaybackQueueManager.isSameTrack(it, track.id) } == true
        if (!liked) {
            if (isCurrent && likedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(track, it) } == true) {
                likedDuringCurrentPlayTrackId = null
            }
            return
        }
        if (!isWaveMode || !isOurWaveActive) return
        appendAiTimeline(track, AiTimelineVerdict.DONE)
        val snapBefore = ourWaveSessionMood.snapshot()
        val phaseBefore = snapBefore.phase
        val confBefore = snapBefore.moodConfidence
        if (phaseBefore == WaveMoodPhase.LOCKED) {
            maybeReinforceLockedVibe(snapBefore, track, liked = true)
        } else {
            markTrackReinforcedOnceInSession(track)
        }
        val likedMap = getArtistVectorMap()
        val likedSlot = likedMap?.resolveTrackSlots(track.artists, track.artists.firstOrNull()?.name.orEmpty())?.primarySlot ?: -1
        val likedFamilyId = if (likedSlot >= 0 && likedMap != null) likedMap.familyId(likedSlot) else 0
        val action = ourWaveSessionMood.onTrackLiked(
            track = track,
            familyId = likedFamilyId,
            isRelatedAnchor = buildAnchorRelationMatcher(likedMap, likedSlot),
        )
        if (isCurrent) {
            // Defer G-counter artist delta to final track outcome so accidental like->unlike does not pollute taste,
            // and avoid triple-counting on top of LikedTracksStore warm-start + outcome learning.
            likedDuringCurrentPlayTrackId = track.id
        }
        val interaction = playbackManager?.currentTrackInteractionSnapshot().takeIf { isCurrent }
        recordOurWaveOutcomeTrace(
            track = track,
            listenedMs = interaction?.listenedMs ?: 0L,
            durationMs = track.durationMs,
            completed = false,
            liked = true,
            verdict = "LIKED",
            endReason = "LIKED",
            isForeground = interaction?.isForeground ?: true,
            seekBackCount = interaction?.seekBackCount ?: 0,
            seekForwardCount = interaction?.seekForwardCount ?: 0,
            replayCount = interaction?.replayCount ?: 0,
            phaseBefore = phaseBefore,
            confBefore = confBefore,
            action = action,
            consumeStartSnapshot = false,
            recordMlOutcome = false,
        )
        if (action.shouldRebuildTail) {
            val current = currentWaveTrack ?: track
            rebuildOurWaveTail(track, current, action.reason)
        } else {
            boostSimilarTracksInTail(track)
        }
    }

    fun onOurWaveTrackLiked(track: FullTrackInfo) {
        onOurWaveTrackLikeChanged(track, liked = true)
    }

    private fun buildAnchorRelationMatcher(
        map: ArtistVectorMap?,
        trackSlot: Int,
    ): ((FullTrackInfo) -> Boolean)? {
        if (map == null || trackSlot < 0) return null
        return { anchor ->
            val anchorSlot = map.resolveTrackSlots(
                anchor.artists,
                anchor.artists.firstOrNull()?.name.orEmpty(),
            )?.primarySlot ?: -1
            anchorSlot >= 0 && (
                anchorSlot == trackSlot ||
                    map.localSimilarityToAnchor(trackSlot, anchorSlot) >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD ||
                    map.localSimilarityToAnchor(anchorSlot, trackSlot) >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD
                )
        }
    }

    private fun maybeReinforceLockedVibe(
        snapBefore: OurWaveSessionSnapshot,
        targetTrack: FullTrackInfo,
        liked: Boolean,
    ) {
        if (snapBefore.phase != WaveMoodPhase.LOCKED || snapBefore.positiveAnchors.isEmpty()) return
        val targetArtistNorm = normalizeGraphArtist(targetTrack.artists.firstOrNull()?.name.orEmpty())
        if (targetArtistNorm.isEmpty()) return
        val hasDistinctAnchor = snapBefore.positiveAnchors.any { anchor ->
            val anchorNorm = normalizeGraphArtist(anchor.artists.firstOrNull()?.name.orEmpty())
            anchorNorm.isNotEmpty() && anchorNorm != targetArtistNorm
        }
        if (!hasDistinctAnchor || !markTrackReinforcedOnceInSession(targetTrack)) return
        onWaveAnchorPositive?.invoke(snapBefore.positiveAnchors, targetTrack, liked)
    }

    private fun markTrackReinforcedOnceInSession(track: FullTrackInfo): Boolean {
        val normId = normalizeCanonicalTrackId(track.id)
        val key = normId.ifBlank {
            "${track.artists.firstOrNull()?.name.orEmpty().trim().lowercase()}|${track.title.trim().lowercase()}"
        }
        if (key.isBlank() || !sessionReinforcedTrackKeys.add(key)) return false
        if (sessionReinforcedTrackKeys.size > MAX_SESSION_REINFORCED_KEYS) {
            val it = sessionReinforcedTrackKeys.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            }
        }
        return true
    }

    private fun evaluateOurWaveOutcome(
        track: FullTrackInfo,
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
        endReason: PlaybackEndReason = if (completed) PlaybackEndReason.NATURAL_END else PlaybackEndReason.USER_SKIP,
        seekBackCount: Int = 0,
        seekForwardCount: Int = 0,
        replayCount: Int = 0,
        isForeground: Boolean = true,
        consumeStartSnapshot: Boolean = true,
        updateSessionMood: Boolean = true,
        trainMicroAiAndLogMl: Boolean = true,
        recordOutcomeTrace: Boolean = true,
        precomputedMoodAction: SessionMoodAction? = null,
    ): SessionMoodAction {
        val snapBefore = ourWaveSessionMood.snapshot()
        val phaseBefore = snapBefore.phase
        val confBefore = snapBefore.moodConfidence
        if (consumeStartSnapshot && trainMicroAiAndLogMl) {
            val playId = trackPlayIds[track.id]
            if (playId != null) {
                if (playId == lastEvaluatedOurWavePlayId) {
                    return SessionMoodAction()
                }
                lastEvaluatedOurWavePlayId = playId
            }
        }
        if (endReason == PlaybackEndReason.STREAM_ERROR ||
            endReason == PlaybackEndReason.STOPPED_OR_CLOSED ||
            endReason == PlaybackEndReason.FOCUS_LOSS ||
            endReason == PlaybackEndReason.NOT_IN_MOOD ||
            endReason == PlaybackEndReason.USER_PICKED_OTHER
        ) {
            if (trainMicroAiAndLogMl && endReason == PlaybackEndReason.USER_PICKED_OTHER) {
                val ignoredStartSnap = activeWaveStartSnapshot?.takeIf { PlaybackQueueManager.isSameTrack(track, it.trackId) }
                recordWaveTelemetryOutcome(
                    track = track,
                    startSnap = ignoredStartSnap,
                    snapBefore = snapBefore,
                    listenedMs = listenedMs,
                    durationMs = durationMs,
                    endReason = "USER_PICKED_OTHER",
                    verdict = "IGN",
                    liked = false,
                    disliked = false,
                    notInMood = false,
                    isForeground = isForeground,
                    seekBack = seekBackCount,
                    seekForward = seekForwardCount,
                    replays = replayCount,
                )
            }
            recordOurWaveOutcomeTrace(
                track = track,
                listenedMs = listenedMs,
                durationMs = durationMs,
                completed = false,
                liked = false,
                verdict = "IGNORED",
                endReason = endReason.name,
                isForeground = isForeground,
                seekBackCount = seekBackCount,
                seekForwardCount = seekForwardCount,
                replayCount = replayCount,
                phaseBefore = phaseBefore,
                confBefore = confBefore,
                action = SessionMoodAction(),
                consumeStartSnapshot = consumeStartSnapshot,
                recordMlOutcome = trainMicroAiAndLogMl,
            )
            return SessionMoodAction()
        }
        val verdict = classifyTrackListen(
            listenedMs = listenedMs,
            durationMs = durationMs,
            completed = completed,
            seekForwardCount = seekForwardCount,
        )
        val startSnap = activeWaveStartSnapshot?.takeIf { PlaybackQueueManager.isSameTrack(track, it.trackId) }
        val rawArtist = track.artists.firstOrNull()?.name.orEmpty()
        val artistKey = startSnap?.microAiArtistKey?.takeIf { it.isNotEmpty() }
            ?: ArtistNameNormalizer.normalizeArtistMatchKey(rawArtist)
        val vectorMapForOutcome = getArtistVectorMap()
        val artistSlot = startSnap?.microAiArtistSlot?.takeIf { it >= 0 }
            ?: vectorMapForOutcome?.resolveTrackSlots(track.artists, rawArtist)?.primarySlot
            ?: -1
        val outcomeFamilyId = if (artistSlot >= 0 && vectorMapForOutcome != null) {
            vectorMapForOutcome.familyId(artistSlot)
        } else {
            0
        }
        val action = if (updateSessionMood) {
            appendAiTimeline(
                track = track,
                verdict = when (verdict) {
                    TrackListenVerdict.POSITIVE_VIBE -> AiTimelineVerdict.DONE
                    TrackListenVerdict.SKIP_NOT_IN_MOOD -> AiTimelineVerdict.SKIP
                    TrackListenVerdict.NEUTRAL -> AiTimelineVerdict.PARTIAL
                },
            )
            // Обучаем граф вкуса на реальных исходах пользователя только внутри подтверждённого вайба (LOCKED),
            // чтобы в фазе EXPLORING не склеивать разножанровые пробные кластеры.
            if (phaseBefore == WaveMoodPhase.LOCKED && snapBefore.positiveAnchors.isNotEmpty()) {
                if (verdict == TrackListenVerdict.SKIP_NOT_IN_MOOD && listenedMs < 20_000L) {
                    val skippedArtist = track.artists.firstOrNull()?.name?.trim().orEmpty()
                    if (skippedArtist.isNotEmpty()) {
                        val anchors = snapBefore.positiveAnchors
                            .mapNotNull { it.artists.firstOrNull()?.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
                            .distinct()
                        if (anchors.isNotEmpty()) {
                            onWaveAnchorSkip?.invoke(anchors, skippedArtist)
                        }
                    }
                } else if (verdict == TrackListenVerdict.POSITIVE_VIBE) {
                    maybeReinforceLockedVibe(snapBefore, track, liked = false)
                }
            }
            val isKnownFav = isTrackCurrentlyLiked(track) ||
                (artistKey.isNotEmpty() && microAiTasteModelStore?.snapshotAggregated()?.artistTaste?.get(artistKey)
                    ?.let { it.posW > it.negW && it.posW >= 1.0f } == true)
            ourWaveSessionMood.onTrackOutcome(
                track = track,
                listenedMs = listenedMs,
                durationMs = durationMs,
                completed = completed,
                seekForwardCount = seekForwardCount,
                familyId = outcomeFamilyId,
                isKnownFavorite = isKnownFav,
                isRelatedAnchor = buildAnchorRelationMatcher(vectorMapForOutcome, artistSlot),
            )
        } else {
            precomputedMoodAction ?: SessionMoodAction()
        }

        val likedFlag = likedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(track, it) } == true &&
            isTrackCurrentlyLiked(track)
        val dislikedFlag = dislikedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(track, it) } == true
        if (consumeStartSnapshot && likedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(track, it) } == true) {
            likedDuringCurrentPlayTrackId = null
        }
        if (consumeStartSnapshot && dislikedFlag) {
            dislikedDuringCurrentPlayTrackId = null
        }

        if (trainMicroAiAndLogMl) {
            val itemVecForLearning = remoteWaveCoordinator?.trackVectorFor(track.id)
                ?: vectorMapForOutcome?.let { vMap ->
                    val buf = FloatArray(ArtistVectorMap.DIM)
                    if (vMap.resolveTrackVectorInto(track.artists, track.artists.firstOrNull()?.name.orEmpty(), buf) != null) {
                        buf
                    } else if (artistSlot >= 0) {
                        vMap.decodeVector(artistSlot)
                    } else {
                        null
                    }
                }
            val learnRes = microAiTasteModelStore?.recordOutcome(
                event = MicroAiTrainingEvent(
                    artistKey = artistKey,
                    artistSlot = artistSlot,
                    artistAffinityBeforePlay = startSnap?.microAiArtistAffinity ?: 0f,
                    featuresBeforePlay = startSnap?.microAiFeatures,
                    mode = startSnap?.microAiMode ?: OurWaveSeeds.modeForSeeds(currentWaveSeeds),
                    phaseAtStart = startSnap?.frozenPhase ?: startSnap?.phaseAtStart ?: phaseBefore,
                    isFocusedArtist = startSnap?.microAiFocusedArtist ?: false,
                    endReason = endReason,
                    listenedMs = listenedMs,
                    durationMs = durationMs,
                    completed = completed,
                    liked = likedFlag,
                    isForeground = isForeground,
                    seekBackCount = seekBackCount,
                    seekForwardCount = seekForwardCount,
                    replayCount = replayCount,
                    timeContext = LocalTimeContext.fromEpochMs(currentTimeMillis(), localTimezoneOffsetMs()),
                    itemVector = itemVecForLearning,
                    vectorEpoch = vectorMapForOutcome?.basisEpoch ?: 0,
                    isLikedBeforePlay = startSnap?.isLikedBeforePlay ?: isTrackCurrentlyLiked(track),
                    isActiveAnchorArtist = artistKey.isNotEmpty() && snapBefore.positiveAnchors.any { anc ->
                        io.github.audiz.likes.normalizeTrackTastePart(anc.artists.firstOrNull()?.name.orEmpty()) == artistKey
                    },
                ),
                repulsionRing = sessionRepulsionRing,
            )
            if (learnRes?.enteredRepulsionRing == true) {
                pruneVectorTwinsFromTail(artistSlot, artistKey, track.id)
            }
            remoteWaveCoordinator?.recordSessionEvent(
                track = track,
                endReason = endReason,
                isForeground = isForeground,
                listenedMs = listenedMs,
                durationMs = durationMs,
                replays = replayCount,
                seekBack = seekBackCount,
                seekForward = seekForwardCount,
                liked = likedFlag,
                disliked = dislikedFlag,
                phase = ourWaveSessionMood.phase.name,
            )
            val telemetryEnd = if (dislikedFlag) "DISLIKE" else endReason.name
            val telemetryVerdict = when {
                dislikedFlag -> "SKIP"
                verdict == TrackListenVerdict.POSITIVE_VIBE -> "POS"
                verdict == TrackListenVerdict.SKIP_NOT_IN_MOOD -> "SKIP"
                else -> "NEUTRAL"
            }
            recordWaveTelemetryOutcome(
                track = track,
                startSnap = startSnap,
                snapBefore = snapBefore,
                listenedMs = listenedMs,
                durationMs = durationMs,
                endReason = telemetryEnd,
                verdict = telemetryVerdict,
                liked = likedFlag,
                disliked = dislikedFlag,
                notInMood = false,
                isForeground = isForeground,
                seekBack = seekBackCount,
                seekForward = seekForwardCount,
                replays = replayCount,
            )
            val fallbackTrackMeta = batchMetaByTrackId[normalizeCanonicalTrackId(track.id)]
            val sbExp = startSnap?.switchbackExp ?: fallbackTrackMeta?.switchbackExp
            val sbArm = startSnap?.switchbackArm ?: fallbackTrackMeta?.switchbackArm
            if (!sbExp.isNullOrBlank()) {
                switchbackController?.onEvaluatedOutcome(sbArm)
            }
        }
        if (recordOutcomeTrace) {
            recordOurWaveOutcomeTrace(
                track = track,
                listenedMs = listenedMs,
                durationMs = durationMs,
                completed = completed,
                liked = likedFlag,
                verdict = if (dislikedFlag) "DISLIKE" else verdict.name,
                endReason = if (dislikedFlag) "DISLIKE" else endReason.name,
                isForeground = isForeground,
                seekBackCount = seekBackCount,
                seekForwardCount = seekForwardCount,
                replayCount = replayCount,
                phaseBefore = startSnap?.phaseAtStart ?: phaseBefore,
                confBefore = confBefore,
                action = action,
                consumeStartSnapshot = consumeStartSnapshot,
                recordMlOutcome = trainMicroAiAndLogMl,
            )
        }
        return action
    }

    private fun recordOurWaveOutcomeTrace(
        track: FullTrackInfo,
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
        liked: Boolean,
        verdict: String,
        endReason: String = "",
        isForeground: Boolean = true,
        seekBackCount: Int = 0,
        seekForwardCount: Int = 0,
        replayCount: Int = 0,
        phaseBefore: WaveMoodPhase,
        confBefore: Float,
        action: SessionMoodAction,
        consumeStartSnapshot: Boolean = true,
        recordMlOutcome: Boolean = true,
    ) {
        val startSnap = activeWaveStartSnapshot?.takeIf { PlaybackQueueManager.isSameTrack(track, it.trackId) }
        if (consumeStartSnapshot && startSnap != null) {
            activeWaveStartSnapshot = null
        }
        val logger = ourWaveTraceLogger ?: return
        val normId = normalizeCanonicalTrackId(track.id)
        val fallbackMeta = if (normId.isNotEmpty()) batchMetaByTrackId[normId] else null
        val effectiveBatchId = startSnap?.batchId ?: fallbackMeta?.batchId
        val effectiveQueuePos = startSnap?.queuePos ?: fallbackMeta?.batchPos ?: -1
        val effectivePropensity = startSnap?.propensity ?: fallbackMeta?.traceItem?.propensity ?: 1f
        val effectiveExplored = startSnap?.explored ?: fallbackMeta?.traceItem?.explored ?: false
        val effectiveBreakdown = startSnap?.scoreBreakdown ?: fallbackMeta?.traceItem
        val effectiveSourceName = startSnap?.source ?: fallbackMeta?.source ?: effectiveWaveSource?.name
        val effectiveAbTest = startSnap?.abTest ?: fallbackMeta?.abTest
        val effectiveSbExp = startSnap?.switchbackExp ?: fallbackMeta?.switchbackExp
        val effectiveSbArm = startSnap?.switchbackArm ?: fallbackMeta?.switchbackArm
        val effectiveSbBlock = startSnap?.switchbackBlockId ?: fallbackMeta?.switchbackBlockId
        val snap = ourWaveSessionMood.snapshot()
        val now = currentTimeMillis()
        val actionName = when {
            action.shouldRebuildTail -> "rebuild_tail"
            action.dropOriginSeedId != null -> "drop_cluster"
            else -> "none"
        }
        logger.recordOutcome(
            WaveOutcomeTrace(
                ts = now,
                batchId = effectiveBatchId,
                source = effectiveSourceName,
                abTest = effectiveAbTest,
                trackId = track.id,
                artist = track.artists.joinToString(", ") { it.name },
                title = track.title,
                queuePos = effectiveQueuePos,
                originSeed = ourWaveSessionMood.originSeedFor(track.id),
                listenedMs = listenedMs,
                durationMs = durationMs,
                completed = completed,
                liked = liked,
                verdict = verdict,
                endReason = endReason,
                isForeground = isForeground,
                seekBack = seekBackCount,
                seekForward = seekForwardCount,
                replays = replayCount,
                propensity = effectivePropensity,
                explored = effectiveExplored,
                freshBefore = startSnap?.freshBeforePlay,
                artistWeightBefore = startSnap?.artistWeightBeforePlay,
                phaseBefore = phaseBefore.name,
                phaseAfter = snap.phase.name,
                confidenceBefore = kotlin.math.round(confBefore * 100f) / 100f,
                confidenceAfter = kotlin.math.round(snap.moodConfidence * 100f) / 100f,
                action = actionName,
                reason = action.reason,
                tdiTeam = effectiveBreakdown?.tdiTeam,
                switchbackExp = effectiveSbExp,
                switchbackArm = effectiveSbArm,
                switchbackBlockId = effectiveSbBlock,
                shiftRatio = kotlin.math.round(snap.shiftRatio * 100f) / 100f,
                cooledArtists = snap.cooledArtists.toList(),
            )
        )
        if (!recordMlOutcome) return
        val roundedFeatures = startSnap?.microAiFeatures?.map { v ->
            kotlin.math.round(v * 10_000f) / 10_000f
        }
        val roundedLogit = startSnap?.microAiLogit?.let { v ->
            kotlin.math.round(v * 10_000f) / 10_000f
        }
        logger.recordMlOutcome(
            WaveMlOutcomeTrace(
                ts = now,
                batchId = effectiveBatchId,
                source = effectiveSourceName,
                abTest = effectiveAbTest,
                trackId = track.id,
                artist = track.artists.joinToString(", ") { it.name },
                title = track.title,
                queuePos = effectiveQueuePos,
                listenedMs = listenedMs,
                durationMs = durationMs,
                completed = completed,
                validCompletion = isValidTrackCompletion(listenedMs, durationMs, completed, seekForwardCount),
                liked = liked,
                endReason = endReason,
                verdict = verdict,
                isForeground = isForeground,
                seekBack = seekBackCount,
                seekForward = seekForwardCount,
                replays = replayCount,
                phaseAtStart = (startSnap?.phaseAtStart ?: phaseBefore).name,
                confidenceAtStart = kotlin.math.round((startSnap?.confidenceAtStart ?: confBefore) * 100f) / 100f,
                propensity = effectivePropensity,
                explored = effectiveExplored,
                scoreAtPick = effectiveBreakdown?.score,
                freshBeforePlay = startSnap?.freshBeforePlay,
                artistWeightBeforePlay = startSnap?.artistWeightBeforePlay,
                isLikedBeforePlay = startSnap?.isLikedBeforePlay ?: false,
                isSoftLikedBeforePlay = startSnap?.isSoftLikedBeforePlay ?: false,
                sessionArtistCooldownBeforePlay = startSnap?.sessionArtistCooldownBeforePlay ?: false,
                tdiTeam = effectiveBreakdown?.tdiTeam,
                tdiRankA = effectiveBreakdown?.tdiRankA ?: -1,
                tdiRankB = effectiveBreakdown?.tdiRankB ?: -1,
                switchbackExp = effectiveSbExp,
                switchbackArm = effectiveSbArm,
                switchbackBlockId = effectiveSbBlock,
                scoreBreakdown = effectiveBreakdown,
                microAiLogit = roundedLogit,
                microAiFeatures = roundedFeatures,
            )
        )
    }

    fun markActiveTrackDisliked(trackId: String) {
        if (!isWaveMode || !isOurWaveActive) return
        val current = currentWaveTrack ?: return
        if (PlaybackQueueManager.isSameTrack(current, trackId)) {
            dislikedDuringCurrentPlayTrackId = current.id
        }
    }

    private fun resolveTelemetryMode(): String =
        if (OurWaveSeeds.extractSceneMedoidSlot(currentWaveSeeds) != null) {
            "SCENE"
        } else {
            OurWaveSeeds.modeForSeeds(currentWaveSeeds).name
        }

    private fun recordWaveTelemetryOutcome(
        track: FullTrackInfo,
        startSnap: ActiveWaveTrackStartSnapshot?,
        snapBefore: OurWaveSessionSnapshot,
        listenedMs: Long,
        durationMs: Long,
        endReason: String,
        verdict: String,
        liked: Boolean,
        disliked: Boolean,
        notInMood: Boolean,
        isForeground: Boolean,
        seekBack: Int,
        seekForward: Int,
        replays: Int,
    ) {
        val store = waveTelemetryQueueStore ?: return
        val normId = normalizeCanonicalTrackId(track.id)
        val fallbackMeta = if (normId.isNotEmpty()) batchMetaByTrackId[normId] else null
        val effectiveSource = startSnap?.source ?: fallbackMeta?.source ?: effectiveWaveSource?.name ?: return
        val effectivePhase = (startSnap?.frozenPhase ?: startSnap?.phaseAtStart ?: snapBefore.phase).name
        val effectiveShift = startSnap?.frozenShiftRatio ?: fallbackMeta?.batchShiftRatio ?: snapBefore.shiftRatio
        val effectiveFeatures = startSnap?.microAiFeatures?.toList()
            ?: fallbackMeta?.traceItem?.frozenFeatures
        val effectivePrior = startSnap?.priorScore ?: fallbackMeta?.traceItem?.priorScore
        val effectivePersonal = startSnap?.personalOffset ?: fallbackMeta?.traceItem?.personalOffset
        val effectiveAcoustic = startSnap?.acousticOffset ?: fallbackMeta?.traceItem?.acousticOffset
        val effectiveReason = startSnap?.reasonCode
            ?: fallbackMeta?.traceItem?.reasonCode
            ?: OurWaveRanker.mapHookSourceToReasonCode(fallbackMeta?.traceItem?.hookSource)
        val effectiveVerifyToken = startSnap?.itemVerifyToken ?: fallbackMeta?.traceItem?.itemVerifyToken
        val primaryNorm = io.github.audiz.likes.normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
        val isActiveAnchorArtist = primaryNorm.isNotEmpty() && snapBefore.positiveAnchors.any { anc ->
            io.github.audiz.likes.normalizeTrackTastePart(anc.artists.firstOrNull()?.name.orEmpty()) == primaryNorm
        }
        val vectorMap = getArtistVectorMap()
        val agg = microAiTasteModelStore?.snapshotAggregated()
        val resolvedModelVer = if (effectiveSource == WaveEngineSource.OUR_SERVER.name) {
            startSnap?.remoteModelVersion
                ?: fallbackMeta?.remoteModelVersion
                ?: remoteWaveCoordinator?.lastServerModelVersion?.takeIf { it > 0 }
                ?: (vectorMap?.version ?: 0)
        } else {
            vectorMap?.version ?: 0
        }
        store.recordOutcome(
            WaveTelemetryOutcomeInput(
                track = track,
                mode = resolveTelemetryMode(),
                source = effectiveSource,
                phase = effectivePhase,
                shiftRatio = effectiveShift,
                reasonCode = effectiveReason,
                listenedMs = listenedMs,
                durationMs = durationMs,
                endReason = endReason,
                verdict = verdict,
                liked = liked,
                disliked = disliked,
                notInMood = notInMood,
                isForeground = isForeground,
                likedBefore = startSnap?.isLikedBeforePlay ?: isTrackCurrentlyLiked(track),
                softLikedBefore = startSnap?.isSoftLikedBeforePlay ?: false,
                activeAnchorArtist = isActiveAnchorArtist,
                seekBack = seekBack,
                seekForward = seekForward,
                replays = replays,
                audioFeatures = getTrackAudioFeatures(track),
                itemVerifyToken = effectiveVerifyToken,
                frozenFeatures = effectiveFeatures,
                priorScore = effectivePrior,
                personalOffset = effectivePersonal,
                propensity = startSnap?.propensity ?: fallbackMeta?.traceItem?.propensity ?: 1f,
                explored = startSnap?.explored ?: fallbackMeta?.traceItem?.explored ?: false,
                queuePos = (startSnap?.queuePos ?: fallbackMeta?.batchPos ?: 0).coerceAtLeast(0),
                acousticOffset = effectiveAcoustic,
                experimentName = startSnap?.switchbackExp ?: fallbackMeta?.switchbackExp,
                experimentArm = startSnap?.switchbackArm ?: fallbackMeta?.switchbackArm,
                basisEpoch = vectorMap?.basisEpoch ?: 0,
                weightsEpoch = agg?.weightsEpoch ?: 0,
                modelVer = resolvedModelVer,
            )
        )
    }

    fun onRecommendationHidden(track: FullTrackInfo, hiddenArtistName: String? = null) {
        if (!isWaveMode) return
        val normArtist = hiddenArtistName?.let { io.github.audiz.likes.normalizeTrackTastePart(it) }.orEmpty()
        if (isOurWaveActive) {
            val current = currentWaveTrack
            val currentMatchesTrack = current != null && PlaybackQueueManager.isSameTrack(current, track.id)
            val currentMatchesArtist = current != null && normArtist.isNotEmpty() &&
                current.artists.flatMap { it.name.split(",") }.any {
                    io.github.audiz.likes.normalizeTrackTastePart(it) == normArtist
                }
            if (currentMatchesTrack || currentMatchesArtist) {
                dislikedDuringCurrentPlayTrackId = current?.id
            }
        }
        val start = (waveCurrentIndex + 1).coerceAtMost(waveTracks.size)
        var removed = 0
        for (i in waveTracks.lastIndex downTo start) {
            val candidate = waveTracks[i]
            val sameTrack = PlaybackQueueManager.isSameTrack(candidate, track.id)
            val sameArtist = normArtist.isNotEmpty() && candidate.artists.flatMap { it.name.split(",") }.any {
                io.github.audiz.likes.normalizeTrackTastePart(it) == normArtist
            }
            if (sameTrack || sameArtist) {
                waveTracks.removeAt(i)
                removed++
            }
        }
        if (removed > 0) {
            playbackManager?.onQueueUpdated()
        }
        if (hiddenArtistName != null) {
            val hiddenKey = ArtistNameNormalizer.normalizeArtistMatchKey(hiddenArtistName)
            if (hiddenKey.isNotEmpty()) {
                microAiTasteModelStore?.recordExplicitArtistPreference(
                    artistKey = hiddenKey,
                    positive = false,
                    weight = 1.5f,
                )
            }
            val map = getArtistVectorMap()
            val hiddenSlot = map?.findSlotByName(hiddenArtistName) ?: -1
            pruneVectorTwinsFromTail(hiddenSlot, hiddenKey)
        }
        if (isOurWaveActive) {
            // Do not call evaluateOurWaveOutcome here: if `track` is currently playing,
            // PlayerTrackRemovalCoordinator immediately invokes onPlayNextTrack() -> skipWaveTrack(),
            // which records the single final outcome with actual listenedMs without double-counting.
            ourWaveSessionMood.originSeedFor(track.id)?.let(::dropOriginSeedFromTail)
        }
    }

    private fun loadNextOurWaveBatch(lastFinishedTrack: FullTrackInfo?, crossfadeMs: Long, source: TrackPlaySource) {
        val engine = ourWaveEngine ?: run {
            playbackManager?.resetLoadingFlags()
            return
        }
        // Если уже идёт загрузка (например, фоновое восстановление сессии при старте), не сбрасываем клик Next,
        // а запоминаем отложенный переход — как только пачка придёт, трек сразу переключится.
        if (isWaveLoading && replenishmentJob?.isActive == true) {
            queuePendingAdvance(source, crossfadeMs)
            return
        }
        val seeds = currentWaveSeeds
        if (source == TrackPlaySource.NEXT && OurWaveSeeds.modeForSeeds(seeds) != OurWaveMode.OFFLINE) {
            // Ручной Next при пустом хвосте должен сразу делать свежую попытку, не упираясь в 60с кэш rate-limit.
            onResetYouTubeAvailability?.invoke()
            engine.clearYouTubeFailureCaches()
        }
        isWaveLoading = true
        pendingAutoAdvanceSource = null
        pendingAutoAdvanceCrossfadeMs = 0L
        playbackManager?.setLoadingFlags(
            next = source == TrackPlaySource.NEXT,
            prev = source == TrackPlaySource.PREV,
            play = source == TrackPlaySource.PLAY,
        )
        replenishmentJob?.cancel()
        replenishmentJob = scope.launch {
            try {
                val excluded = buildSet {
                    lastFinishedTrack?.let { add(it.id) }
                    addAll(wavePastTracks.map { it.id })
                }
                val result = engine.generateBatchWithMeta(
                    seeds = seeds,
                    anchorTrack = ourWaveAnchorTrack ?: lastFinishedTrack,
                    excludedIds = excluded,
                    recentPastTracks = wavePastTracks.toList() + listOfNotNull(lastFinishedTrack),
                    sessionMood = ourWaveSessionMood.snapshot(),
                    aiContext = activeAiWaveContext,
                    recentOutcomeTimeline = recentAiTimeline.toList(),
                )
                val batch = result.tracks
                if (currentWaveSeeds != seeds) {
                    clearPendingAdvanceAndResetLoading()
                    return@launch
                }
                recordBatchMoodFeedback(result)
                if (batch.isNotEmpty()) {
                    applyOurWaveSourceState(result)
                    waveTracks.clear()
                    waveTracks.addAll(batch)
                    waveCurrentIndex = 0
                    isWaveMode = true
                } else {
                    AppLogger.w("WaveManager", "Наша Волна вернула пустую пачку — сохраняем режим волны без сброса")
                    val reason = result.fallbackReason?.takeIf { it.isNotBlank() }
                        ?: "YouTube Music не вернул рекомендации для Нашей Волны"
                    onError?.invoke(reason)
                }
                playbackManager?.onQueueUpdated()
                val pending = consumePendingAdvance()
                val effSource = pending?.first ?: source
                val effCrossfade = pending?.second ?: crossfadeMs
                if (batch.isNotEmpty() && waveTracks.isNotEmpty()) {
                    playFirstRecommendation(source = effSource, crossfadeMs = effCrossfade)
                } else {
                    playbackManager?.resetLoadingFlags()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e("WaveManager", "Ошибка продолжения Нашей Волны: ${e.message}", e)
                onError?.invoke(if (looksLikeNetworkError(e)) NETWORK_ERROR_MESSAGE else "Ошибка продолжения Нашей Волны: ${e.message}")
                pendingAutoAdvanceSource = null
                pendingAutoAdvanceCrossfadeMs = 0L
                playbackManager?.resetLoadingFlags()
            } finally {
                isWaveLoading = false
            }
        }
    }

    fun resetToDefaultWave(autoPlay: Boolean = true) {
        activeAiWaveContext = null
        recentAiTimeline.clear()
        outcomesSinceLastAiRecovery = AI_RECOVERY_MIN_GAP
        currentWaveTitle = null
        currentWaveSeeds = emptyList()
        effectiveWaveSource = null
        isWaveFallback = false
        try {
            saveAppConfig(AppConfigKeys.LAST_WAVE_STYLE, "")
        } catch (e: Throwable) {
            AppLogger.e("WaveManager", "Ошибка сброса стиля волны: ${e.message}", e)
        }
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
            if (remainingAhead <= 4 && replenishmentJob?.isActive != true) {
                replenishWaveAhead(null, track)
            }
        }

        playbackManager?.playTrack(
            targetTrackId = track.id,
            targetTrackTitle = track.title,
            targetArtistName = track.artists.joinToString { it.name },
            targetAlbumId = track.albums.firstOrNull()?.id,
            targetCoverUri = track.coverUri,
            isManualSelection = false,
            isWave = true,
            source = source,
            crossfadeMs = crossfadeMs
        )
    }

    fun playWaveTrackDirect(track: FullTrackInfo, source: TrackPlaySource = TrackPlaySource.PLAY, crossfadeMs: Long = 0L) {
        pendingAutoAdvanceSource = null
        pendingAutoAdvanceCrossfadeMs = 0L
        isWaveMode = true
        activeWaveTrack = track
        val idx = waveTracks.indexOfFirst { it.id == track.id }
        if (idx != -1) {
            waveCurrentIndex = idx
        } else {
            // Если трек из истории отсутствовал в текущей пачке:
            // вставляем его в текущую пачку на текущую позицию, чтобы индекс и очередь были согласованы
            val insertIdx = waveCurrentIndex.coerceIn(0, waveTracks.size)
            waveTracks.add(insertIdx, track)
            waveCurrentIndex = insertIdx
        }
        onTrackPlaybackStarted(track)
        AppLogger.d("WaveManager", "🌊 Волна: Воспроизведение трека из истории: ${track.title}")
        playbackManager?.playTrack(
            targetTrackId = track.id,
            targetTrackTitle = track.title,
            targetArtistName = track.artists.joinToString { it.name },
            targetAlbumId = track.albums.firstOrNull()?.id,
            targetCoverUri = track.coverUri,
            isManualSelection = false,
            isWave = true,
            source = source,
            crossfadeMs = crossfadeMs
        )
    }

    private fun onTrackPlaybackStarted(track: FullTrackInfo) {
        val startTs = currentIsoUtcTimestamp()
        val playId = generatePlayUuid()
        trackStartTimestamps[track.id] = startTs
        trackPlayIds[track.id] = playId

        if (isOurWaveActive) return

        val radioSessionId = waveRadioSessionId ?: ynisonWaveSessionId
        val bId = waveTrackBatchMap[track.id] ?: waveBatchId
        if (!radioSessionId.isNullOrBlank() && !bId.isNullOrBlank()) {
            val albumId = track.albums.firstOrNull()?.id ?: 0
            val trackIdWithAlbum = "${track.id}:$albumId"
            scope.launch {
                repository.sendRotorFeedbackTrackStarted(
                    radioSessionId = radioSessionId,
                    batchId = bId,
                    trackIdWithAlbum = trackIdWithAlbum,
                    timestamp = startTs
                )
            }
        }
    }

    override fun playPrevWaveTrack() {
        try {
            if (!isWaveMode) {
                if (waveTracks.isNotEmpty()) {
                    playWaveTrack(waveCurrentIndex, source = TrackPlaySource.PREV)
                }
                return
            }

            if (wavePastTracks.isEmpty()) {
                AppLogger.d("WaveManager", "🌊 Волна: История назад пуста (достигнут лимит 5 треков)")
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

    /**
     * ⏭ Переход к следующему треку в Моей волне:
     * Если пользователь ранее нажимал «Назад», возвращаемся вперед по истории.
     * Если история вперед исчерпана — пропускаем трек (skip) с запросом новой пачки.
     */
    override fun playNextWaveTrack(crossfadeMs: Long, source: TrackPlaySource) {
        playbackManager?.setLoadingFor(source)

        val current = currentWaveTrack
        while (waveFutureTracks.firstOrNull()?.id?.let { it == current?.id } == true) {
            waveFutureTracks.removeAt(0)
        }

        if (waveFutureTracks.isNotEmpty()) {
            if (current != null && wavePastTracks.lastOrNull()?.id != current.id) {
                wavePastTracks.add(current)
                if (wavePastTracks.size > MAX_WAVE_PAST_TRACKS) {
                    wavePastTracks.removeAt(0)
                }
            }
            val nextTrack = waveFutureTracks.removeAt(0)
            AppLogger.d("WaveManager", "🌊 Волна: Вперед по истории к треку [в истории вперед: ${waveFutureTracks.size}]: ${nextTrack.title}")
            playWaveTrackDirect(nextTrack, source = source, crossfadeMs = crossfadeMs)
        } else {
            skipWaveTrack(crossfadeMs = crossfadeMs, source = source)
        }
    }

    /**
     * 🌊 Возобновить или запустить Мою Волну с сохранением выбранного стиля (без сброса на дефолт)
     */
    override fun resumeOrLoadWave(autoPlay: Boolean, source: TrackPlaySource) {
        if (waveTracks.isNotEmpty()) {
            if (autoPlay) {
                val current = waveTracks.getOrNull(waveCurrentIndex)
                val playingId = playbackManager?.trackId
                if (current != null && (PlaybackQueueManager.isSameTrack(current, playingId) || !isRecentRepeat(current))) {
                    playWaveTrack(waveCurrentIndex, source)
                } else {
                    val index = recommendedIndex(waveCurrentIndex)
                    if (index != null) playWaveTrack(index, source)
                    else loadNextWaveBatchAfterNaturalCompletion(current)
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

    /**
     * ⏭ Пропустить трек в Моей волне (skip):
     * Если в очереди уже есть следующий трек — переключаем мгновенно (Zero Latency)
     * и в фоне отправляем фидбек + обновляем хвост очереди.
     */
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
            val oldTrack = currentWaveTrack
            val flushedStreamError = oldTrack?.let { playbackManager?.lastFlushedOutcomeFor(it.id) }
                ?.takeIf { source == TrackPlaySource.PLAY && it.endReason == PlaybackEndReason.STREAM_ERROR }
            val interaction = playbackManager?.currentTrackInteractionSnapshot()
            val oldListenedMs = flushedStreamError?.listenedMs ?: interaction?.listenedMs ?: 0L
            val oldDurationMs = flushedStreamError?.durationMs?.takeIf { it > 0L }
                ?: oldTrack?.durationMs?.takeIf { it > 0L }
                ?: (interaction?.durationMs ?: 0L)
            val wasPreLocked = oldTrack != null && preLockedTrackId == oldTrack.id
            val savedPreLockedAction = if (wasPreLocked) preLockedMoodAction else null
            preLockedTrackId = null
            preLockedMoodAction = null
            val moodAction = if (oldTrack != null) {
                evaluateOurWaveOutcome(
                    track = oldTrack,
                    listenedMs = oldListenedMs,
                    durationMs = oldDurationMs,
                    completed = false,
                    endReason = flushedStreamError?.endReason ?: PlaybackEndReason.USER_SKIP,
                    seekBackCount = flushedStreamError?.seekBackCount ?: interaction?.seekBackCount ?: 0,
                    seekForwardCount = flushedStreamError?.seekForwardCount ?: interaction?.seekForwardCount ?: 0,
                    replayCount = flushedStreamError?.replayCount ?: interaction?.replayCount ?: 0,
                    isForeground = flushedStreamError?.isForeground ?: interaction?.isForeground ?: true,
                    updateSessionMood = !wasPreLocked,
                    trainMicroAiAndLogMl = true,
                    precomputedMoodAction = savedPreLockedAction,
                )
            } else {
                SessionMoodAction()
            }
            moodAction.dropOriginSeedId?.let(::dropOriginSeedFromTail)
            if (moodAction.triggeredSkipStreak > 0 || moodAction.shouldRebuildTail) {
                pruneRejectedTracksFromTail(dropRejectedSeeds = moodAction.shouldRebuildTail)
            }

            if (oldTrack != null && wavePastTracks.lastOrNull()?.id != oldTrack.id) {
                wavePastTracks.add(oldTrack)
                if (wavePastTracks.size > MAX_WAVE_PAST_TRACKS) {
                    wavePastTracks.removeAt(0)
                }
            }
            waveFutureTracks.clear()

            val shouldTriggerAiRecovery = moodAction.triggeredSkipStreak >= 3 && isAiRecoveryReadyByCooldown()
            val aiRecoveryInFlight = activeTailRebuildHasAiRecovery && replenishmentJob?.isActive == true
            val exploringRebuildInFlight = activeTailRebuildPhase == WaveMoodPhase.EXPLORING &&
                replenishmentJob?.isActive == true &&
                ourWaveSessionMood.phase == WaveMoodPhase.EXPLORING &&
                !shouldTriggerAiRecovery
            val shouldReplaceQueueImmediately = moodAction.shouldRebuildTail &&
                moodAction.triggeredSkipStreak > 0 &&
                ourWaveEngine != null &&
                !shouldTriggerAiRecovery &&
                !aiRecoveryInFlight &&
                !exploringRebuildInFlight
            if (shouldReplaceQueueImmediately) {
                // Drop stale tracks from the rejected phase so the next track starts directly from the new batch.
                val keepCount = (waveCurrentIndex + 1).coerceIn(0, waveTracks.size)
                while (waveTracks.size > keepCount) {
                    waveTracks.removeAt(waveTracks.lastIndex)
                }
                playbackManager?.onQueueUpdated()
                loadNextOurWaveBatch(oldTrack, crossfadeMs = crossfadeMs, source = source)
                return
            }

            val nextIndex = recommendedIndex(waveCurrentIndex + 1, oldTrack?.id)
            if (nextIndex != null) {
                playWaveTrackInternal(nextIndex, source, crossfadeMs, triggerReplenish = false)
                val nextTrack = waveTracks[waveCurrentIndex]
                val shouldRecoverYouTube = isWaveFallback &&
                    OurWaveSeeds.modeForSeeds(currentWaveSeeds) != OurWaveMode.OFFLINE &&
                    canReprobeYouTubeNow?.invoke() == true
                if (shouldRecoverYouTube) {
                    ourWaveEngine?.clearYouTubeFailureCaches()
                }
                if (shouldRecoverYouTube || (!aiRecoveryInFlight && !exploringRebuildInFlight && (moodAction.shouldRebuildTail || shouldTriggerAiRecovery))) {
                    rebuildOurWaveTail(
                        triggerTrack = oldTrack,
                        currentPlayingTrack = nextTrack,
                        reason = when {
                            shouldRecoverYouTube -> "восстановление YouTube"
                            shouldTriggerAiRecovery && !moodAction.shouldRebuildTail -> "ИИ-смена кластера после ${moodAction.triggeredSkipStreak} скипов"
                            else -> moodAction.reason
                        },
                        triggeredSkipStreak = moodAction.triggeredSkipStreak,
                        isProxyRecovery = shouldRecoverYouTube && !moodAction.shouldRebuildTail && !shouldTriggerAiRecovery,
                    )
                } else {
                    val remainingAhead = waveTracks.size - (waveCurrentIndex + 1)
                    if (remainingAhead <= 4) {
                        replenishOurWaveAhead(oldTrack, nextTrack)
                    }
                }
            } else {
                loadNextOurWaveBatch(oldTrack, crossfadeMs = crossfadeMs, source = source)
            }
            return
        }

        val nextIndex = recommendedIndex(waveCurrentIndex + 1, currentWaveTrack?.id)
        if (nextIndex != null) {
            val oldTrack = currentWaveTrack

            if (oldTrack != null && wavePastTracks.lastOrNull()?.id != oldTrack.id) {
                wavePastTracks.add(oldTrack)
                if (wavePastTracks.size > MAX_WAVE_PAST_TRACKS) {
                    wavePastTracks.removeAt(0)
                }
            }
            waveFutureTracks.clear()

            playWaveTrackInternal(nextIndex, source, crossfadeMs, triggerReplenish = false)
            val nextTrack = waveTracks[waveCurrentIndex]

        val radioSessionId = waveRadioSessionId ?: ynisonWaveSessionId
            val batchId = waveBatchId
            if (radioSessionId == null || batchId == null) {
                return
            }

            replenishmentJob?.cancel()
            replenishmentJob = scope.launch {
                try {
                    val oldAlbumId = oldTrack?.albums?.firstOrNull()?.id ?: 0
                    val oldTrackIdWithAlbum = "${oldTrack?.id}:$oldAlbumId"
                    val bId = (oldTrack?.let { waveTrackBatchMap[it.id] }) ?: waveBatchId ?: batchId
                    val playedSeconds = ((playbackManager?.positionMs ?: 0L).toDouble() / 1000.0).coerceAtLeast(0.0)
                    val durSeconds = if ((oldTrack?.durationMs ?: 0L) > 0) (oldTrack!!.durationMs.toDouble() / 1000.0) else playedSeconds
                    val startTs = (oldTrack?.let { trackStartTimestamps[it.id] }) ?: currentIsoUtcTimestamp()
                    val playId = (oldTrack?.let { trackPlayIds[it.id] }) ?: generatePlayUuid()

                    if (oldTrack != null) {
                        repository.sendPlayReport(
                            trackId = oldTrack.id,
                            albumId = oldAlbumId.toString(),
                            radioSessionId = radioSessionId,
                            batchId = bId,
                            totalPlayedSeconds = playedSeconds,
                            endPositionSeconds = playedSeconds,
                            trackLengthSeconds = durSeconds,
                            startTimestamp = startTs,
                            changeReason = "skip",
                            playId = playId
                        )

                        // Добавляем событие skip в буфер фидбеков (без trackLengthSeconds)
                        pendingWaveFeedbacks.add(
                            RotorFeedbackItem(
                                batchId = bId,
                                trackId = oldTrackIdWithAlbum,
                                eventType = "skip",
                                totalPlayedSeconds = playedSeconds,
                                trackLengthSeconds = null
                            )
                        )
                    }

                    val feedbacksToSend = pendingWaveFeedbacks.toList()
                    pendingWaveFeedbacks.clear()

                    val nextAlbumId = nextTrack.albums.firstOrNull()?.id ?: 0
                    val nextTrackIdWithAlbum = "${nextTrack.id}:$nextAlbumId"
                    val transitionQueue = listOf(nextTrackIdWithAlbum)

                    AppLogger.d("WaveManager", "🌊 Волна: отправка ${feedbacksToSend.size} фидбеков (skip: ${oldTrack?.title}), обновляем очередь после ${nextTrack.title}...")
                    val nextResponse = repository.getRotorNextTracks(
                        radioSessionId = radioSessionId,
                        feedbacks = feedbacksToSend,
                        remainingQueue = transitionQueue
                    )

                    // Заменяем треки в очереди ПОСЛЕ текущего играющего (waveCurrentIndex)
                    while (waveTracks.size > waveCurrentIndex + 1) {
                        waveTracks.removeLastOrNull() ?: break
                    }
                    val newTracks = applyRotorBatch(
                        response = nextResponse,
                        replaceQueue = false,
                        excludedIds = setOfNotNull(oldTrack?.id, nextTrack.id),
                    )
                    AppLogger.d("WaveManager", "🌊 Волна: Очередь обновлена новыми рекомендациями (${newTracks.size} шт). Всего в очереди: ${waveTracks.size}")
                    playbackManager?.onQueueUpdated()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.e("WaveManager", "Ошибка обновления очереди после skip: ${e.message}", e)
                }
            }
            return
        }

        val radioSessionId = waveRadioSessionId ?: ynisonWaveSessionId
        val batchId = waveBatchId
        if (radioSessionId == null) {
            if (isWaveLoading && replenishmentJob?.isActive == true) {
                queuePendingAdvance(source, crossfadeMs)
                return
            }
            AppLogger.w("WaveManager", "skipWaveTrack - сессия не готова, перезапускаем")
            if (currentWaveSeeds.isNotEmpty()) {
                startThematicWave(currentWaveTitle, currentWaveSeeds, autoPlay = true, source = source)
            } else {
                loadInitialWave(autoPlay = true, source = source)
            }
            return
        }

        playbackManager?.setLoadingFor(source)
        val current = currentWaveTrack
        if (current != null && wavePastTracks.lastOrNull()?.id != current.id) {
            wavePastTracks.add(current)
            if (wavePastTracks.size > MAX_WAVE_PAST_TRACKS) {
                wavePastTracks.removeAt(0)
            }
        }
        waveFutureTracks.clear()

        replenishmentJob?.cancel()
        replenishmentJob = scope.launch {
            isWaveLoading = true
            try {
                val albumId = current?.albums?.firstOrNull()?.id ?: 0
                val trackIdWithAlbum = "${current?.id}:$albumId"
                val bId = (current?.let { waveTrackBatchMap[it.id] }) ?: waveBatchId ?: batchId ?: ""
                val playedSeconds = ((playbackManager?.positionMs ?: 0L).toDouble() / 1000.0).coerceAtLeast(0.0)
                val durSeconds = if ((current?.durationMs ?: 0L) > 0) (current!!.durationMs.toDouble() / 1000.0) else playedSeconds
                val startTs = (current?.let { trackStartTimestamps[it.id] }) ?: currentIsoUtcTimestamp()
                val playId = (current?.let { trackPlayIds[it.id] }) ?: generatePlayUuid()

                if (current != null) {
                    repository.sendPlayReport(
                        trackId = current.id,
                        albumId = albumId.toString(),
                        radioSessionId = radioSessionId,
                        batchId = bId,
                        totalPlayedSeconds = playedSeconds,
                        endPositionSeconds = playedSeconds,
                        trackLengthSeconds = durSeconds,
                        startTimestamp = startTs,
                        changeReason = "skip",
                        playId = playId
                    )
                    pendingWaveFeedbacks.add(
                        RotorFeedbackItem(
                            batchId = bId,
                            trackId = trackIdWithAlbum,
                            eventType = "skip",
                            totalPlayedSeconds = playedSeconds,
                            trackLengthSeconds = null
                        )
                    )
                }

                val feedbacksToSend = pendingWaveFeedbacks.toList()
                pendingWaveFeedbacks.clear()

                val transitionQueue = emptyList<String>()

                AppLogger.d("WaveManager", "🌊 Волна: очередь пуста, отправка ${feedbacksToSend.size} фидбеков, запрашиваем новую пачку...")
                val initial = repository.getRotorNextTracks(
                    radioSessionId = radioSessionId,
                    feedbacks = feedbacksToSend,
                    remainingQueue = transitionQueue
                )
                val nextResponse = findUnplayedBatch(initial, radioSessionId)
                applyRotorBatch(
                    response = nextResponse,
                    replaceQueue = true,
                    excludedIds = setOfNotNull(current?.id),
                )
                waveCurrentIndex = 0
                isWaveMode = true
                AppLogger.i("WaveManager", "🌊 Волна: Новая пачка из ${waveTracks.size} треков загружена после skip! Запуск первого трека.")

                if (waveTracks.isNotEmpty()) {
                    playFirstRecommendation(source = source)
                } else {
                    playbackManager?.resetLoadingFlags()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e("WaveManager", "Ошибка при skip в Волне: ${e.message}", e)
                onError?.invoke(if (looksLikeNetworkError(e)) NETWORK_ERROR_MESSAGE else "Ошибка при skip в Волне: ${e.message}")
                playbackManager?.resetLoadingFlags()
            } finally {
                isWaveLoading = false
            }
        }
    }

    /**
     * 🌊 Обработка естественного окончания трека (Next не нажималась):
     * Если в истории вперед есть треки (пользователь нажимал назад) -> играем следующий из истории.
     * Иначе: если в текущей пачке еще есть треки (1..4) -> играем следующий.
     * Если доиграл 5-й трек -> загружаем новую пачку из 5 треков.
     */
    override fun onWaveTrackFinished(crossfadeMs: Long) {
        if (!isWaveMode) return
        // Доиграл трек из очереди «Далее»: он не относится к Волне, переход определяет очередь.
        if (playbackManager?.isPlayingUpNextTrack == true) {
            AppLogger.d("WaveManager", "🌊 Волна: доиграл трек очереди, фидбек Волне не отправляется")
            playbackManager?.playNextTrack(source = TrackPlaySource.PLAY, crossfadeMs = crossfadeMs)
            return
        }

        val current = currentWaveTrack
        if (current != null) recordWaveTrackFinished(current)
        val finishedMoodAction = if (isOurWaveActive && current != null) {
            evaluateNaturalCompletionForOurWave(current)
        } else {
            SessionMoodAction()
        }

        while (waveFutureTracks.firstOrNull()?.id?.let { it == current?.id } == true) {
            waveFutureTracks.removeAt(0)
        }

        if (waveFutureTracks.isNotEmpty()) {
            val nextTrack = waveFutureTracks.removeAt(0)
            AppLogger.d("WaveManager", "🌊 Волна: трек доиграл. Переход к следующему из истории: ${nextTrack.title}")
            playWaveTrackDirect(nextTrack, source = TrackPlaySource.PLAY, crossfadeMs = crossfadeMs)
            return
        }

        val nextIndex = recommendedIndex(waveCurrentIndex + 1, current?.id)
        if (nextIndex != null) {
            AppLogger.d("WaveManager", "🌊 Волна: трек доиграл. Переходим к следующему треку пачки ($nextIndex/${waveTracks.size})")
            playWaveTrackInternal(nextIndex, TrackPlaySource.PLAY, crossfadeMs, triggerReplenish = false)
            val nextTrack = waveTracks[waveCurrentIndex]
            if (isOurWaveActive && current != null) {
                val shouldRecoverYouTube = isWaveFallback &&
                    OurWaveSeeds.modeForSeeds(currentWaveSeeds) != OurWaveMode.OFFLINE &&
                    canReprobeYouTubeNow?.invoke() == true
                if (shouldRecoverYouTube) {
                    ourWaveEngine?.clearYouTubeFailureCaches()
                }
                if (finishedMoodAction.shouldRebuildTail || shouldRecoverYouTube) {
                    rebuildOurWaveTail(
                        current,
                        nextTrack,
                        if (shouldRecoverYouTube) "восстановление YouTube" else finishedMoodAction.reason,
                    )
                    return
                }
            }
            val remainingAhead = waveTracks.size - (waveCurrentIndex + 1)
            if (remainingAhead <= 4) {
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

    private fun evaluateNaturalCompletionForOurWave(current: FullTrackInfo): SessionMoodAction {
        val wasPreLocked = preLockedTrackId == current.id
        val savedPreLockedAction = if (wasPreLocked) preLockedMoodAction else null
        preLockedTrackId = null
        preLockedMoodAction = null
        val flushed = playbackManager?.lastFlushedOutcomeFor(current.id)
        val dur = flushed?.durationMs?.takeIf { it > 0L }
            ?: current.durationMs.takeIf { it > 0L }
            ?: (playbackManager?.durationMs ?: 0L)
        val actualListened = flushed?.listenedMs ?: dur
        return evaluateOurWaveOutcome(
            track = current,
            listenedMs = actualListened,
            durationMs = dur,
            completed = flushed?.completed ?: true,
            endReason = flushed?.endReason ?: PlaybackEndReason.NATURAL_END,
            seekBackCount = flushed?.seekBackCount ?: 0,
            seekForwardCount = flushed?.seekForwardCount ?: 0,
            replayCount = flushed?.replayCount ?: 0,
            isForeground = flushed?.isForeground ?: true,
            updateSessionMood = !wasPreLocked,
            trainMicroAiAndLogMl = true,
            precomputedMoodAction = savedPreLockedAction,
        )
    }

    /** Следующим играет трек очереди «Далее»: учитываем завершение текущего трека Волны без перехода. */
    override fun reportWaveTrackFinished(trackId: String?) {
        if (!isWaveMode) return
        val current = currentWaveTrack ?: return
        if (trackId != null && !PlaybackQueueManager.isSameTrack(current, trackId)) return
        recordWaveTrackFinished(current)
        if (isOurWaveActive) {
            evaluateNaturalCompletionForOurWave(current)
        }
    }

    private var lastFinishedPlayId: String? = null

    private fun recordWaveTrackFinished(current: FullTrackInfo) {
        if (wavePastTracks.lastOrNull()?.id != current.id) {
            wavePastTracks.add(current)
            if (wavePastTracks.size > MAX_WAVE_PAST_TRACKS) {
                wavePastTracks.removeAt(0)
            }
        }
        if (isOurWaveActive) return

        val albumId = current.albums.firstOrNull()?.id ?: 0
        val trackIdWithAlbum = "${current.id}:$albumId"
        val bId = waveTrackBatchMap[current.id] ?: waveBatchId ?: ""
        val playedSec = ((playbackManager?.durationMs ?: 0L).toDouble() / 1000.0).coerceAtLeast(0.0)
        val lengthSec = if (current.durationMs > 0) current.durationMs.toDouble() / 1000.0 else playedSec
        val startTs = trackStartTimestamps[current.id] ?: currentIsoUtcTimestamp()
        val playId = trackPlayIds[current.id] ?: generatePlayUuid()
        val radioSessionId = waveRadioSessionId ?: ynisonWaveSessionId
        // Одно прослушивание учитывается один раз, даже если завершение пришло из нескольких источников.
        if (playId == lastFinishedPlayId) return
        lastFinishedPlayId = playId

        if (!radioSessionId.isNullOrBlank() && bId.isNotBlank()) {
            scope.launch {
                repository.sendPlayReport(
                    trackId = current.id,
                    albumId = albumId.toString(),
                    radioSessionId = radioSessionId,
                    batchId = bId,
                    totalPlayedSeconds = playedSec,
                    endPositionSeconds = playedSec,
                    trackLengthSeconds = lengthSec,
                    startTimestamp = startTs,
                    changeReason = "finish",
                    playId = playId
                )
            }
        }

        pendingWaveFeedbacks.add(
            RotorFeedbackItem(
                batchId = bId,
                trackId = trackIdWithAlbum,
                eventType = "trackFinished",
                totalPlayedSeconds = playedSec,
                trackLengthSeconds = lengthSec
            )
        )
    }

    private fun replenishWaveAhead(finishedTrack: FullTrackInfo?, currentPlayingTrack: FullTrackInfo) {
        if (isOurWaveActive) {
            replenishOurWaveAhead(finishedTrack, currentPlayingTrack)
            return
        }

        val radioSessionId = waveRadioSessionId ?: ynisonWaveSessionId ?: return
        if (replenishmentJob?.isActive == true) return
        val seeds = currentWaveSeeds
        replenishmentJob = scope.launch {
            val feedbacksToSend = pendingWaveFeedbacks.toList()
            pendingWaveFeedbacks.clear()
            val retryDelaysMs = longArrayOf(5_000L, 15_000L)
            for (attempt in 0..retryDelaysMs.size) {
                try {
                    val currentAlbumId = currentPlayingTrack.albums.firstOrNull()?.id ?: 0
                    val queueTransition = listOf("${currentPlayingTrack.id}:$currentAlbumId")

                    AppLogger.d("WaveManager", "🌊 Волна: фоновое пополнение очереди (${feedbacksToSend.size} фидбеков, queue: $queueTransition)...")
                    val nextResponse = repository.getRotorNextTracks(
                        radioSessionId = radioSessionId,
                        feedbacks = feedbacksToSend,
                        remainingQueue = queueTransition
                    )

                    if (!isWaveMode || currentWaveSeeds != seeds) return@launch
                    val added = applyRotorBatch(
                        response = nextResponse,
                        replaceQueue = false,
                        excludedIds = setOfNotNull(finishedTrack?.id, currentPlayingTrack.id),
                    )
                    AppLogger.i("WaveManager", "🌊 Волна: Очередь успешно пополнена! Всего треков: ${waveTracks.size}")
                    playbackManager?.onQueueUpdated()
                    if (added.isNotEmpty()) return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.e("WaveManager", "Ошибка при фоновом пополнении Волны: ${e.message}", e)
                }
                val remainingAhead = waveTracks.size - (waveCurrentIndex + 1)
                if (!isWaveMode || currentWaveSeeds != seeds || remainingAhead > 2 || attempt >= retryDelaysMs.size) {
                    return@launch
                }
                val delayMs = retryDelaysMs[attempt]
                AppLogger.d("WaveManager", "🌊 Волна: повторная попытка фонового пополнения через ${delayMs / 1000}с (осталось треков: $remainingAhead)")
                delay(delayMs)
                if (!isWaveMode || currentWaveSeeds != seeds) return@launch
            }
        }
    }

    fun loadNextWaveBatchAfterNaturalCompletion(lastFinishedTrack: FullTrackInfo? = null, crossfadeMs: Long = 0L) {
        if (!isWaveMode) return
        if (isWaveLoading && replenishmentJob?.isActive == true) return
        if (isOurWaveActive) {
            loadNextOurWaveBatch(lastFinishedTrack, crossfadeMs = crossfadeMs, source = TrackPlaySource.PLAY)
            return
        }

        val radioSessionId = waveRadioSessionId ?: ynisonWaveSessionId
        if (radioSessionId == null) {
            loadInitialWave(autoPlay = true, source = TrackPlaySource.PLAY)
            return
        }

        isWaveLoading = true
        playbackManager?.setLoadingFlags(next = false, prev = false, play = true)
        replenishmentJob?.cancel()
        replenishmentJob = scope.launch {
            try {
                val feedbacksToSend = pendingWaveFeedbacks.toList()
                pendingWaveFeedbacks.clear()

                val queueList = emptyList<String>()

                AppLogger.d("WaveManager", "🌊 Волна: пачка завершена, отправка ${feedbacksToSend.size} накопленных фидбеков...")
                val initial = repository.getRotorNextTracks(
                    radioSessionId = radioSessionId,
                    feedbacks = feedbacksToSend,
                    remainingQueue = queueList
                )
                val nextResponse = findUnplayedBatch(initial, radioSessionId)
                applyRotorBatch(
                    response = nextResponse,
                    replaceQueue = true,
                    excludedIds = setOfNotNull(lastFinishedTrack?.id),
                )
                waveCurrentIndex = 0
                isWaveMode = true
                AppLogger.d("WaveManager", "🌊 Волна: Новая пачка из ${waveTracks.size} треков получена после завершения предыдущей! Запуск.")

                if (waveTracks.isNotEmpty()) {
                    playFirstRecommendation(source = TrackPlaySource.PLAY, crossfadeMs = crossfadeMs)
                } else {
                    playbackManager?.resetLoadingFlags()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e("WaveManager", "Ошибка при загрузке следующей пачки Волны: ${e.message}", e)
                onError?.invoke(if (looksLikeNetworkError(e)) NETWORK_ERROR_MESSAGE else "Ошибка при загрузке следующей пачки Волны: ${e.message}")
                playbackManager?.resetLoadingFlags()
            } finally {
                isWaveLoading = false
            }
        }
    }

    private fun applyRotorBatch(
        response: RotorSessionResponse,
        replaceQueue: Boolean,
        excludedIds: Set<String> = emptySet(),
    ): List<FullTrackInfo> {
        waveBatchId = response.batchId
        if (replaceQueue) waveTracks.clear()
        val newTracks = response.sequence.mapNotNull { it.track }
        if (newTracks.size >= 2) {
            onStationArtistsLoaded?.invoke(newTracks.mapNotNull { it.artists.firstOrNull()?.name })
        }
        val existingIds = if (replaceQueue) emptySet() else waveTracks.map { it.id }.toSet()
        val pastIds = wavePastTracks.map { it.id }.toSet()
        val forbiddenIds = buildSet {
            addAll(existingIds)
            addAll(pastIds)
            addAll(excludedIds)
        }
        val filteredNew = newTracks.filter { it.id !in forbiddenIds }.distinctBy { it.id }
        val finalNew = if (filteredNew.isNotEmpty()) {
            filteredNew
        } else {
            newTracks.filter { it.id !in existingIds && it.id !in excludedIds }.distinctBy { it.id }
        }
        waveTracks.addAll(if (replaceQueue && finalNew.isEmpty()) newTracks else finalNew)
        response.batchId?.let { batchId ->
            newTracks.forEach { waveTrackBatchMap[it.id] = batchId }
        }
        response.sequence.forEach { item ->
            val track = item.track
            if (item.liked && track != null) {
                onTrackLiked?.invoke(track.id)
            }
        }
        return newTracks
    }

    override fun onTrackIdResolved(originalTrackId: String, resolvedTrackId: String) {
        if (originalTrackId == resolvedTrackId || resolvedTrackId.isBlank()) return
        fun FullTrackInfo.withResolvedId(): FullTrackInfo =
            if (PlaybackQueueManager.isSameTrack(this, originalTrackId) && realId != resolvedTrackId) {
                copy(realId = resolvedTrackId)
            } else {
                this
            }

        for (i in waveTracks.indices) {
            val updated = waveTracks[i].withResolvedId()
            if (updated !== waveTracks[i]) waveTracks[i] = updated
        }
        for (i in wavePastTracks.indices) {
            val updated = wavePastTracks[i].withResolvedId()
            if (updated !== wavePastTracks[i]) wavePastTracks[i] = updated
        }
        for (i in waveFutureTracks.indices) {
            val updated = waveFutureTracks[i].withResolvedId()
            if (updated !== waveFutureTracks[i]) waveFutureTracks[i] = updated
        }
        activeWaveTrack = activeWaveTrack?.withResolvedId()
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

    /**
     * Сбросить режим Волны при запуске трека не из Волны (из поиска или плейлиста).
     */
    fun resetWaveMode() {
        isWaveMode = false
        pendingAutoAdvanceSource = null
        pendingAutoAdvanceCrossfadeMs = 0L
        replenishmentJob?.cancel()
        activeTailRebuildHasAiRecovery = false
        activeTailRebuildPhase = null
        pendingWaveFeedbacks.clear()
        sessionReinforcedTrackKeys.clear()
        trackStartTimestamps.clear()
        trackPlayIds.clear()
    }
}
