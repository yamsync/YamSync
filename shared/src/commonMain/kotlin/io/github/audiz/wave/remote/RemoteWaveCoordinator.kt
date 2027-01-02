package io.github.audiz.wave.remote

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.addons.AiFilterMode
import io.github.audiz.currentTimeMillis
import io.github.audiz.external.RemoteAudioResolveMode
import io.github.audiz.external.RemoteAudioStreamResolver
import io.github.audiz.external.RemoteResolvedAudioStream
import io.github.audiz.external.defaultYouTubeCoverUrl
import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.external.youtube.ManagedYouTubeGatewayAuthProvider
import io.github.audiz.getDeviceName
import io.github.audiz.getPlatform
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackEndReason
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.LoadedMicroAiAssets
import io.github.audiz.wave.microai.MicroAiAssetLoader
import io.github.audiz.wave.microai.PersonalPack
import io.github.audiz.wave.microai.PersonalPackStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

internal data class RemoteSessionEventRecord(
    val trackId: String,
    val yandexTrackId: Long?,
    val ytVideoId: String?,
    val artist: String?,
    val yandexArtistId: Int?,
    val title: String?,
    val endReason: String,
    val isForeground: Boolean,
    val actualListenedMs: Long,
    val durationMs: Long,
    val replays: Int,
    val seekBack: Int,
    val seekForward: Int,
    val liked: Boolean,
    val disliked: Boolean,
    val notInMood: Boolean,
    val manualPick: Boolean,
    val phase: String?,
    val recordedAtMs: Long,
)

internal class RemoteWaveCoordinator(
    private val scope: CoroutineScope,
    internal val client: RecSysWaveClient,
    private val personalPackStore: PersonalPackStore,
    private val assetLoader: MicroAiAssetLoader? = null,
    private val onAssetsUpdated: ((LoadedMicroAiAssets) -> Unit)? = null,
    private val onManagedYouTubeAccessChanged: ((active: Boolean, shouldAutoEnableYouTube: Boolean) -> Unit)? = null,
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val deviceNameProvider: () -> String = ::getDeviceName,
    private val platformNameProvider: () -> String = { getPlatform().name },
) {
    private val lock = Any()
    private val bgSyncMutex = Mutex()

    @Volatile
    private var loadedPersonalPack: PersonalPack? = null

    @Volatile
    private var managedYouTubeRevokedByAbuse: Boolean = false

    @Volatile
    var lastServerModelVersion: Int = 0
        private set

    private val recentRemoteTracks = LinkedHashMap<String, FullTrackInfo>()
    private val trackVectorsById = LinkedHashMap<String, FloatArray>()
    private val reasonByTrackId = LinkedHashMap<String, Pair<Int, String>>()
    private val sessionEvents = ArrayDeque<RemoteSessionEventRecord>(MAX_SESSION_EVENTS + 4)

    private data class FeedbackAcc(
        var shown: Int = 0,
        var positive: Int = 0,
        var userSkip: Int = 0,
    )

    private val feedbackBuckets = LinkedHashMap<Pair<Int, String>, FeedbackAcc>()

    var uiState by mutableStateOf(buildUiState())
        private set

    var fallbackAudioModeState by mutableStateOf(RemoteAudioResolveMode.fromCode(client.currentFallbackAudioMode()))
        private set

    val isAvailableForRequests: Boolean
        get() = client.isReadyForRequests()

    val isConnectedAndEnabled: Boolean
        get() = client.isConnectedAndEnabled()

    val isAbTestEnabled: Boolean
        get() = client.isAbTestEnabled()

    val fallbackAudioMode: RemoteAudioResolveMode
        get() = RemoteAudioResolveMode.fromCode(client.currentFallbackAudioMode())

    val isFallbackAudioEnabled: Boolean
        get() = fallbackAudioMode.isEnabled

    fun currentPersonalPack(): PersonalPack? = loadedPersonalPack

    fun recentTracksSnapshot(): List<FullTrackInfo> = synchronized(lock) {
        recentRemoteTracks.values.toList().asReversed()
    }

    fun trackVectorFor(trackId: String): FloatArray? {
        val norm = normalizeCanonicalTrackId(trackId)
        if (norm.isBlank()) return null
        val cached = synchronized(lock) { trackVectorsById[norm] }
        if (cached != null) return cached
        return loadedPersonalPack?.decodeTrackVectorById(norm)
    }

    fun markManagedYouTubeAutoEnabledApplied() {
        client.markManagedYouTubeAutoEnabledApplied()
    }

    fun syncManagedYouTubeOnStartup() {
        val creds = client.snapshotCredentials()
        if (!creds.isConnected || creds.authInvalidated || creds.isAutoProvisioned) return
        val nowSec = nowMs() / 1_000L
        val wasYtActive = creds.isManagedYouTubeActive(nowSec)
        if (wasYtActive && !creds.ytAutoEnabledApplied) {
            onManagedYouTubeAccessChanged?.invoke(true, true)
        }
        scope.launch(DispatcherIO) {
            val refreshed = client.ensureValidAccessToken(forceRefresh = true) ?: return@launch
            if (refreshed.isBlank()) return@launch
            val updated = client.snapshotCredentials()
            val active = updated.isManagedYouTubeActive(nowMs() / 1_000L)
            if (active != wasYtActive || updated.ytExpiresAtSec != creds.ytExpiresAtSec) {
                if (active) {
                    managedYouTubeRevokedByAbuse = false
                }
                refreshUiState()
                onManagedYouTubeAccessChanged?.invoke(active, active && !updated.ytAutoEnabledApplied)
            }
        }
    }

    fun createRemoteAudioStreamResolver(): RemoteAudioStreamResolver =
        object : RemoteAudioStreamResolver {
            override fun mode(): RemoteAudioResolveMode = fallbackAudioMode

            override suspend fun resolveForTrack(
                trackId: String,
                forceRefresh: Boolean,
            ): RemoteResolvedAudioStream? {
                if (!isFallbackAudioEnabled) return null
                val normId = normalizeCanonicalTrackId(trackId)
                val cachedTrack = synchronized(lock) { recentRemoteTracks[normId] }
                val artist = cachedTrack?.artists?.firstOrNull()?.name?.trim()?.takeIf { it.isNotEmpty() }
                val title = cachedTrack?.title?.trim()?.takeIf { it.isNotEmpty() }
                val durationMs = cachedTrack?.durationMs?.takeIf { it > 0L }
                val resp = client.resolveAudioStream(
                    RemoteResolveStreamRequest(
                        ytVideoId = extractYouTubeVideoId(trackId),
                        trackId = trackId,
                        artist = artist,
                        title = title,
                        durationMs = durationMs,
                        forceRefresh = forceRefresh,
                    )
                )
                if (resp == null) {
                    if (fallbackAudioModeState != fallbackAudioMode) {
                        scope.launch {
                            refreshUiState()
                            if (!isFallbackAudioEnabled) {
                                onManagedYouTubeAccessChanged?.invoke(false, false)
                            }
                        }
                    }
                    return null
                }
                if (!resp.status.equals("ok", ignoreCase = true)) return null
                val streamUrl = resp.streamUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                val contentLength = resp.contentLength?.takeIf { it > 0L } ?: return null
                return RemoteResolvedAudioStream(
                    streamUrl = streamUrl,
                    coverUrl = resp.coverUrl?.trim()?.takeIf { it.isNotEmpty() },
                    codec = resp.codec?.trim()?.takeIf { it.isNotEmpty() } ?: "mp3",
                    bitrateKbps = resp.bitrateKbps,
                    contentLength = contentLength,
                    expiresAtSec = resp.expiresAt,
                )
            }

            override suspend fun reportDeadStream(trackId: String, failedUrl: String) {
                client.reportDeadAudioStream(
                    RemoteReportDeadStreamRequest(
                        ytVideoId = extractYouTubeVideoId(trackId),
                        trackId = trackId,
                        streamUrl = failedUrl,
                    )
                )
            }
        }

    fun createManagedYouTubeAuthProvider(): ManagedYouTubeGatewayAuthProvider =
        object : ManagedYouTubeGatewayAuthProvider {
            override fun isAvailable(): Boolean =
                client.snapshotCredentials().isManagedYouTubeActive(nowMs() / 1_000L)

            override fun apiBaseUrl(): String =
                client.snapshotCredentials().apiBaseUrl

            override fun deviceId(): String =
                client.snapshotCredentials().deviceId

            override suspend fun getAccessToken(forceRefresh: Boolean): String? {
                val prevYt = client.snapshotCredentials().ytExpiresAtSec
                val token = client.ensureValidAccessToken(forceRefresh = forceRefresh)
                val nextCreds = client.snapshotCredentials()
                if (nextCreds.ytExpiresAtSec != prevYt) {
                    if (nextCreds.isManagedYouTubeActive(nowMs() / 1_000L)) {
                        managedYouTubeRevokedByAbuse = false
                    }
                    refreshUiState()
                }
                return token
            }

            override fun onAccessRejected(statusCode: Int, errorCode: String?) {
                if (statusCode != 403) return
                if (errorCode != "yt_access_expired" &&
                    errorCode != "yt_access_denied" &&
                    errorCode != "yt_abuse_revoked"
                ) {
                    return
                }
                if (errorCode == "yt_abuse_revoked") {
                    managedYouTubeRevokedByAbuse = true
                }
                val changed = client.markManagedYouTubeRejected(errorCode)
                if (changed || errorCode == "yt_abuse_revoked") {
                    AppLogger.w(TAG, "Доступ к YouTube Gateway завершён ($errorCode)")
                    refreshUiState()
                    onManagedYouTubeAccessChanged?.invoke(false, false)
                }
            }
        }

    fun preloadPersonalPack() {
        scope.launch(DispatcherIO) {
            val pack = personalPackStore.load()
            if (pack != null) {
                loadedPersonalPack = pack
                refreshUiState()
                AppLogger.i(TAG, "Загружен персональный кэш рекомендаций (треков=${pack.trackCount})")
            }
        }
    }

    fun resetSessionEvents() = synchronized(lock) {
        sessionEvents.clear()
    }

    fun recordSessionEvent(
        track: FullTrackInfo,
        endReason: PlaybackEndReason,
        isForeground: Boolean,
        listenedMs: Long,
        durationMs: Long,
        replays: Int,
        seekBack: Int,
        seekForward: Int,
        liked: Boolean,
        disliked: Boolean = false,
        notInMood: Boolean = false,
        manualPick: Boolean = false,
        phase: String? = null,
    ) {
        val now = nowMs()
        val normId = normalizeCanonicalTrackId(track.id)
        val ymId = parseYandexTrackId(track.id) ?: track.realId?.let(::parseYandexTrackId)
        val ytId = extractYouTubeVideoId(track.id) ?: track.realId?.let(::extractYouTubeVideoId)
        val primaryArtist = track.artists.firstOrNull()
        val artistName = primaryArtist?.name?.trim()?.takeIf { it.isNotEmpty() }
        val ymArtistId = primaryArtist?.id?.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
        val record = RemoteSessionEventRecord(
            trackId = normId,
            yandexTrackId = ymId,
            ytVideoId = ytId,
            artist = artistName,
            yandexArtistId = ymArtistId,
            title = track.title.trim().takeIf { it.isNotEmpty() },
            endReason = if (notInMood) "USER_SKIP" else endReason.name,
            isForeground = isForeground,
            actualListenedMs = listenedMs.coerceAtLeast(0L),
            durationMs = durationMs.coerceAtLeast(0L),
            replays = replays.coerceAtLeast(0),
            seekBack = seekBack.coerceAtLeast(0),
            seekForward = seekForward.coerceAtLeast(0),
            liked = liked,
            disliked = disliked,
            notInMood = notInMood,
            manualPick = manualPick,
            phase = phase,
            recordedAtMs = now,
        )
        synchronized(lock) {
            if (sessionEvents.size >= MAX_SESSION_EVENTS) {
                sessionEvents.removeFirst()
            }
            sessionEvents.addLast(record)

            val meta = reasonByTrackId[normId]
            if (meta != null && (endReason == PlaybackEndReason.NATURAL_END || endReason == PlaybackEndReason.USER_SKIP || notInMood)) {
                val acc = feedbackBuckets.getOrPut(meta) { FeedbackAcc() }
                val effectiveDur = durationMs.coerceAtLeast(0L)
                val isPositive = liked || (endReason == PlaybackEndReason.NATURAL_END) ||
                    (effectiveDur > 0L && listenedMs * 100L >= effectiveDur * 65L)
                if (isPositive) {
                    acc.positive++
                } else if (endReason == PlaybackEndReason.USER_SKIP || notInMood) {
                    acc.userSkip++
                }
            }
        }
    }

    fun exportSessionEvents(now: Long = nowMs()): List<RemotePlaybackEvent> = synchronized(lock) {
        // Drop stale events from earlier listening hours so old one-off plays cannot hijack active session state.
        while (sessionEvents.isNotEmpty()) {
            val head = sessionEvents.first()
            if (head.recordedAtMs <= now && now - head.recordedAtMs > SESSION_EVENT_MAX_AGE_MS) {
                sessionEvents.removeFirst()
            } else {
                break
            }
        }
        sessionEvents.map { ev ->
            RemotePlaybackEvent(
                trackId = ev.trackId.takeIf { it.isNotBlank() },
                yandexTrackId = ev.yandexTrackId,
                ytVideoId = ev.ytVideoId,
                artist = ev.artist,
                yandexArtistId = ev.yandexArtistId,
                title = ev.title,
                endReason = ev.endReason,
                isForeground = ev.isForeground,
                actualListenedMs = ev.actualListenedMs,
                durationMs = ev.durationMs,
                replays = ev.replays,
                seekBack = ev.seekBack,
                seekForward = ev.seekForward,
                liked = ev.liked,
                disliked = ev.disliked,
                notInMood = ev.notInMood,
                manualPick = ev.manualPick,
                phase = ev.phase,
                tsAgoSec = ((now - ev.recordedAtMs).coerceAtLeast(0L) / 1_000L),
            )
        }
    }

    suspend fun activateWithTicket(rawInput: String): RemoteActivationResult {
        uiState = uiState.copy(isActivating = true, errorMessage = null, statusMessage = null)
        val result = client.activateWithTicket(
            rawInput = rawInput,
            deviceName = deviceNameProvider(),
            platform = platformNameProvider(),
        )
        when (result) {
            is RemoteActivationResult.Success -> {
                managedYouTubeRevokedByAbuse = false
                val creds = client.snapshotCredentials()
                val ytActive = creds.isManagedYouTubeActive(nowMs() / 1_000L)
                uiState = buildUiState(
                    statusMessage = "Подключено (устройств: ${result.devicesUsed}/${result.devicesLimit})",
                )
                onManagedYouTubeAccessChanged?.invoke(ytActive, ytActive && !creds.ytAutoEnabledApplied)
            }
            is RemoteActivationResult.Failure -> {
                uiState = buildUiState(errorMessage = result.userMessage)
            }
        }
        return result
    }

    suspend fun ensureAutoConnected(force: Boolean = false): RemoteActivationResult? {
        if (force) {
            uiState = uiState.copy(isActivating = true, errorMessage = null, statusMessage = null)
        }
        val result = client.autoRegisterIfNeeded(
            deviceName = deviceNameProvider(),
            platform = platformNameProvider(),
            force = force,
        )
        when (result) {
            is RemoteActivationResult.Success -> {
                managedYouTubeRevokedByAbuse = false
                AppLogger.i(TAG, "Сервер рекомендаций подключён автоматически")
                uiState = buildUiState(
                    statusMessage = if (force) "Подключено автоматически" else uiState.statusMessage,
                )
            }
            is RemoteActivationResult.Failure -> {
                AppLogger.d(TAG, "Автоподключение сервера рекомендаций отложено: ${result.userMessage}")
                if (force) {
                    uiState = buildUiState(errorMessage = result.userMessage)
                }
            }
            null -> {
                if (force) {
                    uiState = buildUiState()
                }
            }
        }
        return result
    }

    fun resetCircuitBreaker() {
        client.resetCircuitBreaker()
    }

    fun toggleEnabled(enabled: Boolean) {
        client.setEnabled(enabled)
        AppLogger.i(TAG, "Сервер рекомендаций: ${if (enabled) "включён" else "выключен"}")
        refreshUiState()
    }

    fun toggleAbTestEnabled(enabled: Boolean) {
        client.setAbTestEnabled(enabled)
        client.resetCircuitBreaker()
        AppLogger.i(TAG, "A/B-тест волны: ${if (enabled) "включён (ИИ+ / ИИ)" else "выключен (только ИИ+)"}")
        refreshUiState()
    }

    fun toggleFeedbackOptIn(optIn: Boolean) {
        client.setFeedbackOptIn(optIn)
        refreshUiState()
    }

    fun disconnect() {
        managedYouTubeRevokedByAbuse = false
        client.disconnect()
        resetSessionEvents()
        uiState = buildUiState(statusMessage = "Сервер рекомендаций отключён")
        onManagedYouTubeAccessChanged?.invoke(false, false)
    }

    suspend fun requestNextBatch(
        request: RemoteNextRequest,
        isBackgroundPrefetch: Boolean,
        allowYandex: Boolean,
        allowYouTube: Boolean,
        preferYandex: Boolean,
        isDeadTrackId: (String) -> Boolean,
        clientBasisEpoch: Int?,
        onUpdateAvailable: (() -> Unit)? = null,
    ): Pair<List<FullTrackInfo>, RemoteNextResponse>? {
        return when (val result = client.fetchNext(request, isBackgroundPrefetch)) {
            is RemoteNextCallResult.Success -> {
                val resp = result.response
                if (resp.modelVersion > 0) {
                    lastServerModelVersion = resp.modelVersion
                }
                val tracks = ArrayList<FullTrackInfo>(resp.tracks.size)
                val sameEpoch = clientBasisEpoch != null && clientBasisEpoch == resp.serverBasisEpoch
                for (dto in resp.tracks) {
                    val playable = toPlayableTrack(
                        dto = dto,
                        allowYandex = allowYandex,
                        allowYouTube = allowYouTube,
                        preferYandex = preferYandex,
                        isDeadTrackId = isDeadTrackId,
                    ) ?: continue
                    tracks.add(playable)
                    val normId = normalizeCanonicalTrackId(playable.id)
                    val decodedVec = if (sameEpoch) {
                        RemoteBase64.decodeNormalizedTrackVector(dto.trackVecB64)
                    } else {
                        null
                    }
                    synchronized(lock) {
                        recentRemoteTracks.remove(normId)
                        recentRemoteTracks[normId] = playable
                        while (recentRemoteTracks.size > MAX_RECENT_REMOTE_TRACKS) {
                            val oldest = recentRemoteTracks.entries.firstOrNull()?.key ?: break
                            recentRemoteTracks.remove(oldest)
                        }
                        if (decodedVec != null) {
                            trackVectorsById.remove(normId)
                            trackVectorsById[normId] = decodedVec
                            while (trackVectorsById.size > MAX_TRACK_VECTOR_CACHE) {
                                val oldest = trackVectorsById.entries.firstOrNull()?.key ?: break
                                trackVectorsById.remove(oldest)
                            }
                        }
                        val key = resp.modelVersion to dto.reasonCode
                        reasonByTrackId[normId] = key
                        while (reasonByTrackId.size > MAX_REASON_CACHE) {
                            val oldest = reasonByTrackId.entries.firstOrNull()?.key ?: break
                            reasonByTrackId.remove(oldest)
                        }
                        feedbackBuckets.getOrPut(key) { FeedbackAcc() }.shown++
                    }
                }
                if (resp.updateAvailable) {
                    onUpdateAvailable?.invoke()
                }
                val wasFallbackEnabled = isFallbackAudioEnabled
                val fallbackChanged = client.syncFallbackAudioMode(resp.fallbackAudioMode)
                if (fallbackChanged) {
                    refreshUiState()
                }
                val ytDelta = client.syncManagedYouTubeExpiry(resp.ytExpiresAt)
                if (ytDelta.changed) {
                    if (ytDelta.isActiveNow) {
                        managedYouTubeRevokedByAbuse = false
                    }
                    refreshUiState()
                    if (ytDelta.needsTokenRefresh) {
                        scope.launch(DispatcherIO) {
                            client.ensureValidAccessToken(forceRefresh = true)
                            refreshUiState()
                            onManagedYouTubeAccessChanged?.invoke(ytDelta.isActiveNow, ytDelta.shouldAutoEnableYouTube)
                        }
                    } else {
                        onManagedYouTubeAccessChanged?.invoke(ytDelta.isActiveNow, ytDelta.shouldAutoEnableYouTube)
                    }
                } else if (wasFallbackEnabled && !isFallbackAudioEnabled) {
                    onManagedYouTubeAccessChanged?.invoke(false, false)
                }
                tracks to resp
            }
            is RemoteNextCallResult.Fallback -> {
                if (result.authInvalidated) {
                    refreshUiState()
                }
                AppLogger.d(TAG, "Переход на локальный подбор рекомендаций (${result.reason})")
                null
            }
        }
    }

    fun scheduleBackgroundMaintenance(
        vectorMap: ArtistVectorMap?,
        tasteArtists: List<RemoteTasteArtist>,
        clusterAnchors: List<RemoteTasteArtist>,
        dislikedArtists: List<String>,
        allowedSources: List<String>,
        aiFilterMode: AiFilterMode,
        allowedAiArtistIds: List<Int>,
        forceAssetUpdate: Boolean = false,
        forcePersonalPack: Boolean = false,
    ) {
        if (!client.isConnectedAndEnabled()) return
        scope.launch(DispatcherIO) {
            runBackgroundMaintenance(
                vectorMap = vectorMap,
                tasteArtists = tasteArtists,
                clusterAnchors = clusterAnchors,
                dislikedArtists = dislikedArtists,
                allowedSources = allowedSources,
                aiFilterMode = aiFilterMode,
                allowedAiArtistIds = allowedAiArtistIds,
                forceAssetUpdate = forceAssetUpdate,
                forcePersonalPack = forcePersonalPack,
            )
        }
    }

    internal suspend fun runBackgroundMaintenance(
        vectorMap: ArtistVectorMap?,
        tasteArtists: List<RemoteTasteArtist>,
        clusterAnchors: List<RemoteTasteArtist>,
        dislikedArtists: List<String>,
        allowedSources: List<String>,
        aiFilterMode: AiFilterMode,
        allowedAiArtistIds: List<Int>,
        forceAssetUpdate: Boolean = false,
        forcePersonalPack: Boolean = false,
    ): Boolean = bgSyncMutex.withLock {
        if (!client.isConnectedAndEnabled()) return@withLock false
        var activeMap = vectorMap

        if (forceAssetUpdate && assetLoader != null) {
            val updated = downloadAndInstallAssets()
            if (updated != null) {
                activeMap = updated.vectorMap
            }
        }

        val now = nowMs()
        val creds = client.snapshotCredentials()
        val packNeedsSync = forcePersonalPack ||
            loadedPersonalPack == null ||
            (activeMap != null && loadedPersonalPack?.basisEpoch != activeMap.basisEpoch) ||
            (now - creds.lastPersonalPackAtMs >= PERSONAL_PACK_REFRESH_INTERVAL_MS)

        var syncedPack = false
        if (packNeedsSync && activeMap != null && allowedSources.isNotEmpty()) {
            uiState = uiState.copy(isSyncingPack = true, errorMessage = null)
            try {
                val aiPolicy = aiPolicyFor(aiFilterMode)
                val req = RemotePersonalPackRequest(
                    clientBasisEpoch = activeMap.basisEpoch,
                    tasteArtists = tasteArtists.take(RecSysWaveClient.MAX_TASTE_ARTISTS),
                    clusterAnchors = clusterAnchors.take(RecSysWaveClient.MAX_TASTE_ARTISTS),
                    dislikedArtists = dislikedArtists.take(RecSysWaveClient.MAX_DISLIKED_ARTISTS),
                    allowedSources = allowedSources,
                    aiPolicy = aiPolicy,
                    allowedAiArtistIds = allowedAiArtistIds.take(100),
                    limit = DEFAULT_PERSONAL_PACK_LIMIT,
                )
                when (val packRes = client.fetchPersonalPack(req)) {
                    is RemotePackCallResult.Success -> {
                        val saved = personalPackStore.save(packRes.bytes)
                        saved.onSuccess { parsed ->
                            loadedPersonalPack = parsed
                            client.recordPersonalPackSynced(now)
                            syncedPack = true
                            AppLogger.i(TAG, "Обновлён персональный кэш рекомендаций (треков=${parsed.trackCount})")
                        }.onFailure { err ->
                            AppLogger.w(TAG, "Не удалось сохранить персональный кэш: ${err.message}")
                            if (forcePersonalPack) {
                                uiState = buildUiState(errorMessage = "Не удалось сохранить персональный кэш на устройство")
                            }
                        }
                    }
                    is RemotePackCallResult.EpochMismatch -> {
                        if (assetLoader != null) {
                            val updated = downloadAndInstallAssets()
                            if (updated != null && updated.vectorMap.basisEpoch == packRes.serverBasisEpoch) {
                                val retryRes = client.fetchPersonalPack(
                                    req.copy(clientBasisEpoch = updated.vectorMap.basisEpoch)
                                )
                                if (retryRes is RemotePackCallResult.Success) {
                                    personalPackStore.save(retryRes.bytes).onSuccess { parsed ->
                                        loadedPersonalPack = parsed
                                        client.recordPersonalPackSynced(now)
                                        syncedPack = true
                                    }.onFailure { err ->
                                        AppLogger.w(TAG, "Не удалось сохранить персональный кэш после обновления базы: ${err.message}")
                                    }
                                }
                            }
                        }
                        if (!syncedPack && forcePersonalPack) {
                            AppLogger.w(TAG, "Не удалось обновить персональный кэш после смены эпохи (${packRes.serverBasisEpoch})")
                            uiState = buildUiState(errorMessage = "Не удалось обновить персональный кэш (версия базы)")
                        }
                    }
                    is RemotePackCallResult.RateLimited -> {
                        AppLogger.w(TAG, "Обновление персонального кэша ограничено сервером (retry_after=${packRes.retryAfterSec}с)")
                        if (forcePersonalPack) {
                            uiState = buildUiState(errorMessage = formatPersonalPackRateLimitMessage(packRes.retryAfterSec))
                        }
                    }
                    is RemotePackCallResult.Fallback -> {
                        AppLogger.w(TAG, "Не удалось обновить персональный кэш (${packRes.reason})")
                        if (packRes.authInvalidated) {
                            uiState = buildUiState(
                                errorMessage = if (forcePersonalPack) "Сессия устройства истекла — подключите его заново" else null,
                            )
                        } else if (forcePersonalPack) {
                            uiState = buildUiState(errorMessage = formatPersonalPackErrorMessage(packRes.reason))
                        }
                    }
                }
            } finally {
                if (syncedPack) {
                    uiState = buildUiState(
                        statusMessage = if (forcePersonalPack) "Персональный кэш обновлён" else uiState.statusMessage,
                    )
                } else {
                    uiState = uiState.copy(isSyncingPack = false)
                }
            }
        }

        if (creds.feedbackOptIn && now - creds.lastFeedbackAtMs >= FEEDBACK_INTERVAL_MS) {
            flushDailyFeedback()
        }
        syncedPack
    }

    private suspend fun downloadAndInstallAssets(): LoadedMicroAiAssets? {
        val loader = assetLoader ?: return null
        val downloaded = client.fetchAssetUpdates() ?: return null
        val installed = loader.installOtaBundle(
            vectorsBytes = downloaded.vectorsBytes,
            expectedVectorsSha256 = downloaded.vectorsSha256,
            catalogBytes = downloaded.catalogBytes,
            expectedCatalogSha256 = downloaded.catalogSha256,
        ).getOrNull() ?: return null
        onAssetsUpdated?.invoke(installed)
        AppLogger.i(TAG, "Обновлены локальные данные рекомендаций (артистов=${installed.vectorMap.artistCount})")
        return installed
    }

    private suspend fun flushDailyFeedback() {
        val payload = synchronized(lock) {
            if (feedbackBuckets.isEmpty()) return@synchronized null
            val byModel = feedbackBuckets.entries.groupBy { it.key.first }
            val latestModel = byModel.keys.maxOrNull() ?: return@synchronized null
            val stats = byModel[latestModel].orEmpty()
                .filter { it.value.shown > 0 }
                .map { (key, acc) ->
                    RemoteFeedbackReasonStat(
                        reasonCode = key.second,
                        shown = acc.shown,
                        positive = acc.positive,
                        userSkip = acc.userSkip,
                    )
                }
            if (stats.isEmpty()) null else RemoteFeedbackRequest(modelVersion = latestModel, statsByReason = stats)
        } ?: return
        if (client.sendDailyFeedback(payload)) {
            synchronized(lock) { feedbackBuckets.clear() }
        }
    }

    private fun refreshUiState() {
        fallbackAudioModeState = RemoteAudioResolveMode.fromCode(client.currentFallbackAudioMode())
        uiState = buildUiState()
    }

    private fun buildUiState(
        statusMessage: String? = null,
        errorMessage: String? = null,
    ): RemoteWaveConnectionUiState {
        val creds = client.snapshotCredentials()
        val nowSec = nowMs() / 1_000L
        val ytActive = creds.isManagedYouTubeActive(nowSec)
        val ytExpired = creds.isManagedYouTubeExpired(nowSec)
        return RemoteWaveConnectionUiState(
            isConnected = creds.isConnected,
            isEnabled = creds.enabled,
            abTestEnabled = creds.abTestEnabled,
            isActivating = false,
            isSyncingPack = false,
            authNeedsReconnect = creds.isConnected && creds.authInvalidated,
            devicesUsed = creds.devicesUsed,
            devicesLimit = creds.devicesLimit,
            personalPackTracks = loadedPersonalPack?.trackCount ?: 0,
            lastPackSyncAtMs = creds.lastPersonalPackAtMs,
            feedbackOptIn = creds.feedbackOptIn,
            isAutoProvisioned = creds.isAutoProvisioned,
            canAutoConnect = client.hasDefaultEndpoint(),
            managedYouTubeActive = ytActive,
            managedYouTubeExpiresAtSec = creds.ytExpiresAtSec,
            managedYouTubeExpired = ytExpired,
            managedYouTubeRevokedByAbuse = creds.isConnected && !creds.authInvalidated && !ytActive && managedYouTubeRevokedByAbuse,
            statusMessage = statusMessage,
            errorMessage = errorMessage,
        )
    }

    companion object {
        private const val TAG = "RemoteWaveCoordinator"
        private const val MAX_SESSION_EVENTS = 30
        internal const val SESSION_EVENT_MAX_AGE_MS = 90L * 60_000L
        private const val MAX_RECENT_REMOTE_TRACKS = 2_500
        private const val MAX_TRACK_VECTOR_CACHE = 512
        private const val MAX_REASON_CACHE = 512
        private const val DEFAULT_PERSONAL_PACK_LIMIT = 4_000
        private const val PERSONAL_PACK_REFRESH_INTERVAL_MS = 12L * 60 * 60 * 1_000L
        private const val FEEDBACK_INTERVAL_MS = 24L * 60 * 60 * 1_000L

        internal fun formatPersonalPackRateLimitMessage(retryAfterSec: Long?): String {
            val sec = retryAfterSec?.takeIf { it > 0L } ?: return "Слишком частые обновления кэша — попробуйте позже"
            val minutes = ((sec + 59L) / 60L).coerceAtLeast(1L)
            return if (minutes >= 60L) {
                val hours = (minutes + 30L) / 60L
                "Лимит обновлений кэша — попробуйте примерно через $hours ч."
            } else {
                "Лимит обновлений кэша — попробуйте через $minutes мин."
            }
        }

        internal fun formatPersonalPackErrorMessage(reason: String): String = when {
            reason == "network_error" -> "Не удалось обновить персональный кэш: проверьте подключение к сети"
            reason == "auth_unavailable" || reason == "auth_retry_exhausted" ->
                "Не удалось обновить персональный кэш: ошибка авторизации"
            reason.startsWith("http_") -> "Не удалось обновить персональный кэш (код ${reason.removePrefix("http_")})"
            else -> "Не удалось обновить персональный кэш"
        }

        internal fun aiPolicyFor(mode: AiFilterMode): String = when (mode) {
            AiFilterMode.SKIP_IN_WAVE -> "exclude"
            AiFilterMode.LABELS -> "allow_suspect"
            AiFilterMode.OFF -> "allow_all"
        }

        internal fun parseYandexTrackId(trackId: String): Long? {
            val clean = trackId.removePrefix("local:").substringBefore(":").trim()
            if (clean.isEmpty() || !clean.all { it.isDigit() }) return null
            return clean.toLongOrNull()?.takeIf { it > 0L }
        }

        internal fun toPlayableTrack(
            dto: RemoteTrackDto,
            allowYandex: Boolean,
            allowYouTube: Boolean,
            preferYandex: Boolean,
            isDeadTrackId: (String) -> Boolean,
        ): FullTrackInfo? {
            if (!allowYandex && !allowYouTube) return null
            val ymStr = if (allowYandex && (dto.yandexTrackId ?: 0L) > 0L) dto.yandexTrackId.toString() else null
            val ytStr = if (allowYouTube && !dto.ytVideoId.isNullOrBlank()) "yt:${dto.ytVideoId.trim()}" else null
            val ymUsable = ymStr != null && !isDeadTrackId(ymStr)
            val ytUsable = ytStr != null && !isDeadTrackId(ytStr)
            val primaryId: String
            val backupId: String?
            when {
                preferYandex && ymUsable -> {
                    primaryId = ymStr!!
                    backupId = if (ytUsable) ytStr else null
                }
                ytUsable -> {
                    primaryId = ytStr!!
                    backupId = if (ymUsable) ymStr else null
                }
                ymUsable -> {
                    primaryId = ymStr!!
                    backupId = null
                }
                else -> return null
            }
            val artistName = dto.artist.trim().ifEmpty { "Unknown Artist" }
            val title = dto.title.trim().ifEmpty { return null }
            val albums = if ((dto.yandexAlbumId ?: 0L) > 0L || dto.year > 0 || dto.genre.isNotBlank()) {
                listOf(
                    FullAlbumInfo(
                        id = dto.yandexAlbumId ?: 0L,
                        title = "",
                        year = dto.year.takeIf { it > 1900 },
                        genre = dto.genre.takeIf { it.isNotBlank() },
                    )
                )
            } else {
                emptyList()
            }
            val remoteCover = dto.coverUrl?.trim()?.takeIf {
                it.startsWith("http://") || it.startsWith("https://")
            }
            val resolvedCover = if (primaryId.startsWith("yt:")) {
                remoteCover ?: defaultYouTubeCoverUrl(primaryId)
            } else {
                defaultYouTubeCoverUrl(primaryId)
            }
            return FullTrackInfo(
                id = primaryId,
                realId = backupId,
                title = title,
                artists = listOf(FullArtistInfo(id = dto.yandexArtistId ?: 0L, name = artistName)),
                albums = albums,
                coverUri = resolvedCover,
                durationMs = dto.durationMs.coerceAtLeast(0L),
                available = true,
            )
        }
    }
}
