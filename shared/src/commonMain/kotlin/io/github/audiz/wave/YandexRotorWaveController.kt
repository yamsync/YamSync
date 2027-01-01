package io.github.audiz.wave

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.TrackPlaySource
import io.github.audiz.api.MusicRepository
import io.github.audiz.api.RotorFeedbackItem
import io.github.audiz.api.currentIsoUtcTimestamp
import io.github.audiz.api.generatePlayUuid
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.RotorSessionResponse
import io.github.audiz.player.NETWORK_ERROR_MESSAGE
import io.github.audiz.player.looksLikeNetworkError
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class YandexRotorWaveController(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    private val isRecentRepeat: (FullTrackInfo) -> Boolean,
    private val awaitRecentHistory: suspend () -> Unit,
    private val host: WaveSessionHost,
) {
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

    private val pendingWaveFeedbacks = mutableListOf<RotorFeedbackItem>()
    private val waveTrackBatchMap = mutableMapOf<String, String>()
    private var lastFinishedPlayId: String? = null

    val hasActiveSession: Boolean
        get() = activeRotorSessionId() != null

    // Personal Ynison session ID must never leak into thematic (genre/mood/artist) waves.
    private fun activeRotorSessionId(): String? =
        if (host.currentWaveSeeds.isEmpty()) waveRadioSessionId ?: ynisonWaveSessionId
        else waveRadioSessionId

    fun clearSessionState(clearIds: Boolean = true) {
        if (clearIds) {
            waveRadioSessionId = null
            waveBatchId = null
        }
        pendingWaveFeedbacks.clear()
        waveTrackBatchMap.clear()
    }

    fun clearPendingFeedbacks() {
        pendingWaveFeedbacks.clear()
    }

    fun refreshYnisonSession() {
        if (host.currentWaveSeeds.isEmpty()) {
            initializePersonalWave(autoPlay = false, source = TrackPlaySource.PLAY)
            return
        }
        scope.launch {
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
            } finally {
                isFetchingYnison = false
            }
        }
    }

    fun initializePersonalWave(
        autoPlay: Boolean,
        source: TrackPlaySource,
        restoredTrack: FullTrackInfo? = null,
    ) {
        clearSessionState(clearIds = true)
        if (autoPlay) {
            host.clearPendingAdvance()
            host.setLoadingFor(source)
        }
        host.replaceReplenishmentJob {
            host.setWaveLoading(true)
            isFetchingYnison = true
            try {
                val (response, sid) = createSessionForSeeds(
                    seeds = emptyList(),
                    avoidRecentRepeats = autoPlay,
                )
                if (host.currentWaveSeeds.isNotEmpty()) {
                    host.clearPendingAdvanceAndResetLoading()
                    return@replaceReplenishmentJob
                }
                if (restoredTrack != null && (!host.isWaveMode || host.currentWaveTrack?.id != restoredTrack.id)) {
                    host.clearPendingAdvanceAndResetLoading()
                    return@replaceReplenishmentJob
                }
                installFreshRotorResponse(
                    response = response,
                    radioSessionId = sid,
                    restoredTrack = restoredTrack,
                )
                AppLogger.d("WaveManager", "Волна инициализирована! Загружено треков: ${host.waveTracks.size}, batchId: $waveBatchId")

                host.finishInitialBatchPlayback(autoPlay = autoPlay, source = source, restoredTrack = restoredTrack)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLogger.e("WaveManager", "Ошибка инициализации Волны: ${e.message}", e)
                if (autoPlay || host.hasPendingAutoAdvance) {
                    host.onError(if (looksLikeNetworkError(e)) NETWORK_ERROR_MESSAGE else "Ошибка инициализации Волны: ${e.message}")
                    host.clearPendingAdvance()
                    host.resetLoadingFlags()
                }
            } finally {
                isFetchingYnison = false
                host.setWaveLoading(false)
            }
        }
    }

    fun startThematicWave(
        title: String?,
        seeds: List<String>,
        autoPlay: Boolean,
        source: TrackPlaySource,
        restoredTrack: FullTrackInfo?,
    ) {
        clearSessionState(clearIds = true)
        if (autoPlay) {
            host.clearPendingAdvance()
            host.setLoadingFor(source)
        }

        host.replaceReplenishmentJob {
            host.setWaveLoading(true)
            try {
                AppLogger.d("WaveManager", "Запуск тематической Волны '$title', seeds=$seeds")
                val (response, sid) = createSessionForSeeds(
                    seeds = seeds,
                    avoidRecentRepeats = autoPlay,
                )
                val parsedTracks = response.sequence.mapNotNull { it.track }.distinctBy { it.id }
                if (parsedTracks.isEmpty()) {
                    throw IllegalStateException("Для волны не найдено доступных треков")
                }

                if (host.currentWaveSeeds != seeds) {
                    host.clearPendingAdvanceAndResetLoading()
                    return@replaceReplenishmentJob
                }
                if (restoredTrack != null && (!host.isWaveMode || host.currentWaveTrack?.id != restoredTrack.id)) {
                    host.clearPendingAdvanceAndResetLoading()
                    return@replaceReplenishmentJob
                }
                installFreshRotorResponse(
                    response = response,
                    radioSessionId = sid,
                    restoredTrack = restoredTrack,
                    preParsedTracks = parsedTracks,
                )
                AppLogger.i("WaveManager", "Тематическая Волна запущена! Загружено треков: ${host.waveTracks.size}, radioSessionId: $waveRadioSessionId, batchId: $waveBatchId")

                host.finishInitialBatchPlayback(autoPlay = autoPlay, source = source, restoredTrack = restoredTrack)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLogger.e("WaveManager", "Ошибка запуска тематической Волны '$title' ($seeds): ${e.message}", e)
                // Preserve selected genre/theme and saved style on errors so offline startup or transient failures never reset to personal wave.
                if (autoPlay || host.hasPendingAutoAdvance) {
                    val waveName = title?.takeIf { it.isNotBlank() } ?: "выбранная волна"
                    val message = if (looksLikeNetworkError(e)) {
                        NETWORK_ERROR_MESSAGE
                    } else {
                        val reason = e.message?.takeIf { it.contains("Яндекс Плюс", ignoreCase = true) }
                            ?.let { " ($it)" } ?: ""
                        "Волна «$waveName» сейчас недоступна$reason"
                    }
                    host.onError(message)
                    host.clearPendingAdvance()
                    host.resetLoadingFlags()
                }
            } finally {
                host.setWaveLoading(false)
                if ((autoPlay || host.hasPendingAutoAdvance) && host.waveTracks.isEmpty()) {
                    host.clearPendingAdvance()
                    host.resetLoadingFlags()
                }
            }
        }
    }

    fun notifyTrackStarted(track: FullTrackInfo, startTs: String) {
        val radioSessionId = activeRotorSessionId()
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

    fun recordTrackFinished(current: FullTrackInfo) {
        val albumId = current.albums.firstOrNull()?.id ?: 0
        val trackIdWithAlbum = "${current.id}:$albumId"
        val bId = waveTrackBatchMap[current.id] ?: waveBatchId ?: ""
        val playedSec = (host.getPlaybackDurationMs().toDouble() / 1000.0).coerceAtLeast(0.0)
        val lengthSec = if (current.durationMs > 0) current.durationMs.toDouble() / 1000.0 else playedSec
        val startTs = host.getTrackStartTimestamp(current.id) ?: currentIsoUtcTimestamp()
        val playId = host.getTrackPlayId(current.id) ?: generatePlayUuid()
        val radioSessionId = activeRotorSessionId()
        // Deduplicate completion callbacks that can arrive from multiple playback listeners.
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

    fun refreshTailAfterSkip(oldTrack: FullTrackInfo?, nextTrack: FullTrackInfo) {
        val seeds = host.currentWaveSeeds
        val radioSessionId = activeRotorSessionId()
        val batchId = waveBatchId

        host.replaceReplenishmentJob {
            try {
                val feedbacksToSend = if (radioSessionId != null && batchId != null) {
                    reportSkipAndDrainFeedbacks(oldTrack, radioSessionId, batchId)
                } else {
                    emptyList()
                }
                val nextAlbumId = nextTrack.albums.firstOrNull()?.id ?: 0
                val transitionQueue = listOf("${nextTrack.id}:$nextAlbumId")

                AppLogger.d("WaveManager", "🌊 Волна: отправка ${feedbacksToSend.size} фидбеков (skip: ${oldTrack?.title}), обновляем очередь после ${nextTrack.title}...")
                val nextResponse = fetchNextTracksOrRecreateSession(
                    seeds = seeds,
                    radioSessionId = radioSessionId,
                    feedbacks = feedbacksToSend,
                    remainingQueue = transitionQueue,
                    avoidRecentRepeats = false,
                )

                if (!host.isWaveMode || host.currentWaveSeeds != seeds ||
                    host.currentWaveTrack?.id != nextTrack.id || host.waveFutureTracks.isNotEmpty()
                ) {
                    return@replaceReplenishmentJob
                }
                while (host.waveTracks.size > host.waveCurrentIndex + 1) {
                    host.waveTracks.removeLastOrNull() ?: break
                }
                val newTracks = applyRotorBatch(
                    response = nextResponse,
                    replaceQueue = false,
                    excludedIds = setOfNotNull(oldTrack?.id, nextTrack.id),
                )
                AppLogger.d("WaveManager", "🌊 Волна: Очередь обновлена новыми рекомендациями (${newTracks.size} шт). Всего в очереди: ${host.waveTracks.size}")
                host.onQueueUpdated()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e("WaveManager", "Ошибка обновления очереди после skip: ${e.message}", e)
            }
        }
    }

    fun loadBatchAfterExhaustedSkip(
        current: FullTrackInfo?,
        source: TrackPlaySource,
        crossfadeMs: Long,
    ) {
        val seeds = host.currentWaveSeeds
        val radioSessionId = activeRotorSessionId()
        val batchId = waveBatchId
        if (radioSessionId == null) {
            if (host.isWaveLoading && host.isReplenishmentActive) {
                host.queuePendingAdvance(source, crossfadeMs)
                return
            }
            AppLogger.w("WaveManager", "skipWaveTrack - сессия не готова, перезапускаем")
            host.onRestartCurrentWave(autoPlay = true, source = source)
            return
        }

        host.setLoadingFor(source)
        host.replaceReplenishmentJob {
            host.setWaveLoading(true)
            try {
                val feedbacksToSend = reportSkipAndDrainFeedbacks(current, radioSessionId, batchId ?: "")
                AppLogger.d("WaveManager", "🌊 Волна: очередь пуста, отправка ${feedbacksToSend.size} фидбеков, запрашиваем новую пачку...")
                val nextResponse = fetchNextTracksOrRecreateSession(
                    seeds = seeds,
                    radioSessionId = radioSessionId,
                    feedbacks = feedbacksToSend,
                    remainingQueue = emptyList(),
                    avoidRecentRepeats = true,
                )
                if (!host.isWaveMode || host.currentWaveSeeds != seeds) {
                    host.clearPendingAdvanceAndResetLoading()
                    return@replaceReplenishmentJob
                }
                if (nextResponse.sequence.none { it.track != null }) {
                    host.resetLoadingFlags()
                    return@replaceReplenishmentJob
                }
                applyRotorBatch(
                    response = nextResponse,
                    replaceQueue = true,
                    excludedIds = setOfNotNull(current?.id),
                )
                host.setWaveModeAndIndex(mode = true, index = 0)
                AppLogger.i("WaveManager", "🌊 Волна: Новая пачка из ${host.waveTracks.size} треков загружена после skip! Запуск первого трека.")

                if (host.waveTracks.isNotEmpty()) {
                    host.playFirstRecommendation(source = source)
                } else {
                    host.resetLoadingFlags()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e("WaveManager", "Ошибка при skip в Волне: ${e.message}", e)
                host.onError(if (looksLikeNetworkError(e)) NETWORK_ERROR_MESSAGE else "Ошибка при skip в Волне: ${e.message}")
                host.resetLoadingFlags()
            } finally {
                host.setWaveLoading(false)
            }
        }
    }

    fun replenishAhead(finishedTrack: FullTrackInfo?, currentPlayingTrack: FullTrackInfo) {
        if (host.isReplenishmentActive) return
        val seeds = host.currentWaveSeeds
        var radioSessionId = activeRotorSessionId()
        host.replaceReplenishmentJob {
            val feedbacksToSend = if (radioSessionId != null) {
                pendingWaveFeedbacks.toList().also { pendingWaveFeedbacks.clear() }
            } else {
                emptyList()
            }
            val retryDelaysMs = longArrayOf(5_000L, 15_000L)
            for (attempt in 0..retryDelaysMs.size) {
                try {
                    val currentAlbumId = currentPlayingTrack.albums.firstOrNull()?.id ?: 0
                    val queueTransition = listOf("${currentPlayingTrack.id}:$currentAlbumId")

                    AppLogger.d("WaveManager", "🌊 Волна: фоновое пополнение очереди (${feedbacksToSend.size} фидбеков, queue: $queueTransition)...")
                    val nextResponse = fetchNextTracksOrRecreateSession(
                        seeds = seeds,
                        radioSessionId = radioSessionId,
                        feedbacks = feedbacksToSend,
                        remainingQueue = queueTransition,
                        avoidRecentRepeats = false,
                    )
                    radioSessionId = activeRotorSessionId()

                    if (!host.isWaveMode || host.currentWaveSeeds != seeds) return@replaceReplenishmentJob
                    val added = applyRotorBatch(
                        response = nextResponse,
                        replaceQueue = false,
                        excludedIds = setOfNotNull(finishedTrack?.id, currentPlayingTrack.id),
                    )
                    AppLogger.i("WaveManager", "🌊 Волна: Очередь успешно пополнена! Всего треков: ${host.waveTracks.size}")
                    host.onQueueUpdated()
                    if (added.isNotEmpty()) return@replaceReplenishmentJob
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.e("WaveManager", "Ошибка при фоновом пополнении Волны: ${e.message}", e)
                }
                val remainingAhead = host.waveTracks.size - (host.waveCurrentIndex + 1)
                if (!host.isWaveMode || host.currentWaveSeeds != seeds || remainingAhead > 2 || attempt >= retryDelaysMs.size) {
                    return@replaceReplenishmentJob
                }
                val delayMs = retryDelaysMs[attempt]
                AppLogger.d("WaveManager", "🌊 Волна: повторная попытка фонового пополнения через ${delayMs / 1000}с (осталось треков: $remainingAhead)")
                delay(delayMs)
                if (!host.isWaveMode || host.currentWaveSeeds != seeds) return@replaceReplenishmentJob
            }
        }
    }

    fun loadNextBatchAfterNaturalCompletion(lastFinishedTrack: FullTrackInfo? = null, crossfadeMs: Long = 0L) {
        val seeds = host.currentWaveSeeds
        val radioSessionId = activeRotorSessionId()
        if (radioSessionId == null) {
            if (host.isWaveLoading && host.isReplenishmentActive) {
                host.queuePendingAdvance(TrackPlaySource.PLAY, crossfadeMs)
                return
            }
            host.onRestartCurrentWave(autoPlay = true, source = TrackPlaySource.PLAY)
            return
        }

        host.setWaveLoading(true)
        host.setLoadingPlayFlag()
        host.replaceReplenishmentJob {
            try {
                val feedbacksToSend = pendingWaveFeedbacks.toList()
                pendingWaveFeedbacks.clear()

                AppLogger.d("WaveManager", "🌊 Волна: пачка завершена, отправка ${feedbacksToSend.size} накопленных фидбеков...")
                val nextResponse = fetchNextTracksOrRecreateSession(
                    seeds = seeds,
                    radioSessionId = radioSessionId,
                    feedbacks = feedbacksToSend,
                    remainingQueue = emptyList(),
                    avoidRecentRepeats = true,
                )
                if (!host.isWaveMode || host.currentWaveSeeds != seeds) {
                    host.clearPendingAdvanceAndResetLoading()
                    return@replaceReplenishmentJob
                }
                if (nextResponse.sequence.none { it.track != null }) {
                    host.resetLoadingFlags()
                    return@replaceReplenishmentJob
                }
                applyRotorBatch(
                    response = nextResponse,
                    replaceQueue = true,
                    excludedIds = setOfNotNull(lastFinishedTrack?.id),
                )
                host.setWaveModeAndIndex(mode = true, index = 0)
                AppLogger.d("WaveManager", "🌊 Волна: Новая пачка из ${host.waveTracks.size} треков получена после завершения предыдущей! Запуск.")

                if (host.waveTracks.isNotEmpty()) {
                    host.playFirstRecommendation(source = TrackPlaySource.PLAY, crossfadeMs = crossfadeMs)
                } else {
                    host.resetLoadingFlags()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e("WaveManager", "Ошибка при загрузке следующей пачки Волны: ${e.message}", e)
                host.onError(if (looksLikeNetworkError(e)) NETWORK_ERROR_MESSAGE else "Ошибка при загрузке следующей пачки Волны: ${e.message}")
                host.resetLoadingFlags()
            } finally {
                host.setWaveLoading(false)
            }
        }
    }

    private suspend fun createSessionForSeeds(
        seeds: List<String>,
        avoidRecentRepeats: Boolean,
    ): Pair<RotorSessionResponse, String?> {
        if (seeds.isEmpty()) {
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

            val effectiveSid = rotorResponse.radioSessionId ?: sid
            val response = if (avoidRecentRepeats) findUnplayedBatch(rotorResponse, effectiveSid) else rotorResponse
            return response to (response.radioSessionId ?: effectiveSid)
        }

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
        var response = if (avoidRecentRepeats) findUnplayedBatch(initial, sid) else initial
        val parsedTracks = response.sequence.mapNotNull { it.track }.distinctBy { it.id }
        if (parsedTracks.isEmpty() && seeds.size > 1) {
            initial = repository.createRotorSession(listOf(seeds.first()))
            sid = initial.radioSessionId
            response = if (avoidRecentRepeats) findUnplayedBatch(initial, sid) else initial
        }
        return response to (response.radioSessionId ?: sid)
    }

    private suspend fun fetchNextTracksOrRecreateSession(
        seeds: List<String>,
        radioSessionId: String?,
        feedbacks: List<RotorFeedbackItem>,
        remainingQueue: List<String>,
        avoidRecentRepeats: Boolean,
    ): RotorSessionResponse {
        if (!radioSessionId.isNullOrBlank()) {
            try {
                val initial = repository.getRotorNextTracks(
                    radioSessionId = radioSessionId,
                    feedbacks = feedbacks,
                    remainingQueue = remainingQueue,
                )
                val response = if (avoidRecentRepeats) findUnplayedBatch(initial, radioSessionId) else initial
                if (!response.terminated && response.sequence.any { it.track != null }) {
                    return response
                }
                AppLogger.w(
                    "WaveManager",
                    "🌊 Rotor сессия $radioSessionId завершилась (terminated=${response.terminated}, tracks=${response.sequence.size}) — пересоздаём для seeds=$seeds",
                )
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                if (!isExpiredSessionError(e)) throw e
                AppLogger.w(
                    "WaveManager",
                    "🌊 Rotor сессия $radioSessionId истекла (${e.message}) — пересоздаём для seeds=$seeds",
                )
            }
        } else {
            AppLogger.d("WaveManager", "🌊 Rotor сессия отсутствует — создаём новую для seeds=$seeds")
        }

        val (freshResponse, freshSid) = createSessionForSeeds(seeds, avoidRecentRepeats = avoidRecentRepeats)
        if (host.currentWaveSeeds == seeds) {
            waveRadioSessionId = freshSid
            waveBatchId = freshResponse.batchId
            waveTrackBatchMap.clear()
        }
        return freshResponse
    }

    private fun isExpiredSessionError(e: Throwable): Boolean {
        if (looksLikeNetworkError(e)) return false
        val msg = e.message ?: return false
        return msg.contains("HTTP 404") ||
            msg.contains("HTTP 410") ||
            msg.contains("HTTP 400") ||
            msg.contains("HTTP 422")
    }

    private suspend fun reportSkipAndDrainFeedbacks(
        skippedTrack: FullTrackInfo?,
        radioSessionId: String,
        fallbackBatchId: String,
    ): List<RotorFeedbackItem> {
        if (skippedTrack != null) {
            val albumId = skippedTrack.albums.firstOrNull()?.id ?: 0
            val trackIdWithAlbum = "${skippedTrack.id}:$albumId"
            val bId = waveTrackBatchMap[skippedTrack.id] ?: waveBatchId ?: fallbackBatchId
            val playedSeconds = (host.getPlaybackPositionMs().toDouble() / 1000.0).coerceAtLeast(0.0)
            val durSeconds = if (skippedTrack.durationMs > 0) skippedTrack.durationMs.toDouble() / 1000.0 else playedSeconds
            val startTs = host.getTrackStartTimestamp(skippedTrack.id) ?: currentIsoUtcTimestamp()
            val playId = host.getTrackPlayId(skippedTrack.id) ?: generatePlayUuid()

            repository.sendPlayReport(
                trackId = skippedTrack.id,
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
        return feedbacksToSend
    }

    private fun installFreshRotorResponse(
        response: RotorSessionResponse,
        radioSessionId: String?,
        restoredTrack: FullTrackInfo?,
        preParsedTracks: List<FullTrackInfo>? = null,
    ) {
        waveRadioSessionId = radioSessionId
        waveBatchId = response.batchId
        clearSessionState(clearIds = false)
        host.clearTrackSessionState()
        val parsedTracks = preParsedTracks ?: response.sequence.mapNotNull { it.track }.distinctBy { it.id }
        if (parsedTracks.size >= 2) {
            host.onStationArtistsLoaded(parsedTracks.mapNotNull { it.artists.firstOrNull()?.name })
        }
        host.installInitialTracks(parsedTracks, restoredTrack)
        host.onQueueUpdated()
        response.batchId?.let { bId ->
            parsedTracks.forEach { t -> waveTrackBatchMap[t.id] = bId }
        }
        response.sequence.forEach { item ->
            val t = item.track
            if (item.liked && t != null) {
                host.onTrackLiked(t.id)
            }
        }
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

    private fun applyRotorBatch(
        response: RotorSessionResponse,
        replaceQueue: Boolean,
        excludedIds: Set<String> = emptySet(),
    ): List<FullTrackInfo> {
        waveBatchId = response.batchId
        if (replaceQueue) {
            host.waveTracks.clear()
            host.clearWaveFutureTracks()
        }
        val newTracks = response.sequence.mapNotNull { it.track }
        if (newTracks.size >= 2) {
            host.onStationArtistsLoaded(newTracks.mapNotNull { it.artists.firstOrNull()?.name })
        }
        val existingIds = if (replaceQueue) emptySet() else host.waveTracks.map { it.id }.toSet()
        val pastIds = host.wavePastTracks.map { it.id }.toSet()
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
        host.waveTracks.addAll(if (replaceQueue && finalNew.isEmpty()) newTracks else finalNew)
        response.batchId?.let { batchId ->
            newTracks.forEach { waveTrackBatchMap[it.id] = batchId }
        }
        response.sequence.forEach { item ->
            val track = item.track
            if (item.liked && track != null) {
                host.onTrackLiked(track.id)
            }
        }
        return newTracks
    }
}
