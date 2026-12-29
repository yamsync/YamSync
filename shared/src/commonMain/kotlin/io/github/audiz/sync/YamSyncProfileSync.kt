package io.github.audiz.sync

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.models.YamSyncMicroAiArtistDelta
import io.github.audiz.models.YamSyncMicroAiReplica
import io.github.audiz.models.YamSyncTrackPlayStat
import io.github.audiz.models.YamSyncWaveProfilePayload
import io.github.audiz.player.TrackPlayStatEntry
import io.github.audiz.player.TrackPlayStatsStore
import io.github.audiz.wave.ArtistSimilarityStore
import io.github.audiz.wave.microai.MicroAiArtistDelta
import io.github.audiz.wave.microai.MicroAiDeviceReplica
import io.github.audiz.wave.microai.TasteModelStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class YamSyncProfileSync(
    private val scope: CoroutineScope,
    private val client: YamSyncClient,
    private val getArtistSimilarityStore: () -> ArtistSimilarityStore?,
    private val getTrackPlayStatsStore: () -> TrackPlayStatsStore?,
    private val getTasteModelStore: () -> TasteModelStore?,
    private val onStatusMessage: (String?) -> Unit,
    private val onErrorMessage: (String?) -> Unit,
) {
    var isSyncingWaveProfile by mutableStateOf(false)
        private set
    var waveProfileSyncMessage by mutableStateOf<String?>(null)
        private set

    fun syncWaveProfile(connected: YamSyncConnectionState.Connected, mode: String) {
        if (isSyncingWaveProfile) return
        val targetIp = connected.pairInfo.ip
        val targetPort = connected.pairInfo.port
        val token = connected.pairInfo.token
        if (targetIp.isBlank() || targetPort <= 0) return

        isSyncingWaveProfile = true
        waveProfileSyncMessage = null
        scope.launch {
            try {
                val similarityStore = getArtistSimilarityStore()
                val statsStore = getTrackPlayStatsStore()
                val tasteStore = getTasteModelStore()
                similarityStore?.awaitLoaded()
                statsStore?.awaitLoaded()
                tasteStore?.awaitLoaded()
                val outgoing = if (mode == YamSyncManager.WAVE_SYNC_PULL_ONLY) {
                    YamSyncWaveProfilePayload(mode = YamSyncManager.WAVE_SYNC_PULL_ONLY)
                } else {
                    exportLocalWaveProfile(mode)
                }
                val result = withContext(DispatcherIO) {
                    client.exchangeWaveProfile(targetIp, targetPort, token, outgoing)
                }
                result.fold(
                    onSuccess = { remote ->
                        var mergedEdges = 0
                        var mergedStats = 0
                        var mergedReplicas = 0
                        if (mode == YamSyncManager.WAVE_SYNC_MERGE || mode == YamSyncManager.WAVE_SYNC_PULL_ONLY) {
                            mergedEdges = similarityStore?.mergeEdges(remote.similarityEdges) ?: 0
                            mergedStats = statsStore?.mergeEntries(remote.trackStats.map { it.toStoreEntry() }) ?: 0
                            mergedReplicas = tasteStore?.mergeReplicas(remote.microAiReplicas.mapValues { it.value.toStoreReplica() }) ?: 0
                        }
                        val totalArtists = similarityStore?.artistCount() ?: 0
                        val replicaSuffix = if (mergedReplicas > 0) ", +$mergedReplicas реплик ИИ" else ""
                        waveProfileSyncMessage = when (mode) {
                            YamSyncManager.WAVE_SYNC_PUSH_ONLY ->
                                "Профиль отправлен на ${connected.peer.name} (артистов в графе: $totalArtists)"
                            YamSyncManager.WAVE_SYNC_PULL_ONLY ->
                                "Получено с ${connected.peer.name}: +$mergedEdges связей, +$mergedStats треков$replicaSuffix"
                            else ->
                                "Синхронизировано: граф $totalArtists артистов (+$mergedEdges связей, +$mergedStats треков$replicaSuffix)"
                        }
                        onStatusMessage(waveProfileSyncMessage)
                    },
                    onFailure = { err ->
                        val msg = err.message.orEmpty()
                        waveProfileSyncMessage = if ("UNSUPPORTED_WAVE_PROFILE_SYNC" in msg) {
                            "Обновите приложение на ${connected.peer.name} для синхронизации Нашей Волны"
                        } else {
                            "Не удалось синхронизировать профиль: $msg"
                        }
                        onErrorMessage(waveProfileSyncMessage)
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } finally {
                isSyncingWaveProfile = false
            }
        }
    }

    fun handleIncomingWaveProfile(incoming: YamSyncWaveProfilePayload): YamSyncWaveProfilePayload {
        if (incoming.mode != YamSyncManager.WAVE_SYNC_PULL_ONLY) {
            val similarityStore = getArtistSimilarityStore()
            val statsStore = getTrackPlayStatsStore()
            val tasteStore = getTasteModelStore()
            val mergedEdges = similarityStore?.mergeEdges(incoming.similarityEdges) ?: 0
            val mergedStats = statsStore?.mergeEntries(incoming.trackStats.map { it.toStoreEntry() }) ?: 0
            val mergedReplicas = tasteStore?.mergeReplicas(incoming.microAiReplicas.mapValues { it.value.toStoreReplica() }) ?: 0
            val totalArtists = similarityStore?.artistCount() ?: 0
            val replicaSuffix = if (mergedReplicas > 0) ", +$mergedReplicas реплик ИИ" else ""
            scope.launch(Dispatchers.Main) {
                waveProfileSyncMessage = "Получен профиль волны: граф $totalArtists артистов (+$mergedEdges связей, +$mergedStats треков$replicaSuffix)"
                onStatusMessage(waveProfileSyncMessage)
            }
        }
        return if (incoming.mode == YamSyncManager.WAVE_SYNC_PUSH_ONLY) {
            YamSyncWaveProfilePayload(mode = YamSyncManager.WAVE_SYNC_PUSH_ONLY)
        } else {
            exportLocalWaveProfile(incoming.mode)
        }
    }

    private fun exportLocalWaveProfile(mode: String): YamSyncWaveProfilePayload = YamSyncWaveProfilePayload(
        version = 1,
        mode = mode,
        similarityEdges = getArtistSimilarityStore()?.exportEdges().orEmpty(),
        trackStats = getTrackPlayStatsStore()?.exportEntries().orEmpty().map { it.toSyncStat() },
        microAiReplicas = getTasteModelStore()?.exportReplicas().orEmpty().mapValues { it.value.toSyncReplica() },
    )

    private fun MicroAiDeviceReplica.toSyncReplica(): YamSyncMicroAiReplica =
        YamSyncMicroAiReplica(
            seq = seq,
            stepCount = stepCount,
            playCount = playCount,
            skipCount = skipCount,
            deltaBias = deltaBias,
            deltaWeights = deltaWeights,
            artistDeltas = artistDeltas.mapValues { (_, d) ->
                YamSyncMicroAiArtistDelta(
                    posW = d.posW,
                    negW = d.negW,
                    alpha = d.alpha,
                    beta = d.beta,
                    hourHist = d.hourHist,
                )
            },
            tasteVectorEpoch = tasteVectorEpoch,
            tasteVector = tasteVector,
        )

    private fun YamSyncMicroAiReplica.toStoreReplica(): MicroAiDeviceReplica =
        MicroAiDeviceReplica(
            seq = seq,
            stepCount = stepCount,
            playCount = playCount,
            skipCount = skipCount,
            deltaBias = deltaBias,
            deltaWeights = deltaWeights,
            artistDeltas = artistDeltas.mapValues { (_, d) ->
                MicroAiArtistDelta(
                    posW = d.posW,
                    negW = d.negW,
                    alpha = d.alpha,
                    beta = d.beta,
                    hourHist = d.hourHist,
                )
            },
            tasteVectorEpoch = tasteVectorEpoch,
            tasteVector = tasteVector,
        )

    private fun TrackPlayStatEntry.toSyncStat(): YamSyncTrackPlayStat = YamSyncTrackPlayStat(
        key = key,
        trackId = trackId,
        artist = artist,
        title = title,
        version = version,
        album = album,
        year = year,
        genre = genre,
        coverUri = coverUri,
        durationMs = durationMs,
        playCount = playCount,
        completedCount = completedCount,
        skipCount = skipCount,
        recentSkips = recentSkips,
        decayedRecentPlays = decayedRecentPlays,
        lastPlayedAt = lastPlayedAt,
        lastCompletedAt = lastCompletedAt,
        lastSkippedAt = lastSkippedAt,
    )

    private fun YamSyncTrackPlayStat.toStoreEntry(): TrackPlayStatEntry =
        TrackPlayStatEntry(
            key = key,
            trackId = trackId,
            artist = artist,
            title = title,
            version = version,
            album = album,
            year = year,
            genre = genre,
            coverUri = coverUri,
            durationMs = durationMs,
            playCount = playCount,
            completedCount = completedCount,
            skipCount = skipCount,
            recentSkips = recentSkips,
            decayedRecentPlays = decayedRecentPlays,
            lastPlayedAt = lastPlayedAt,
            lastCompletedAt = lastCompletedAt,
            lastSkippedAt = lastSkippedAt,
        )
}
