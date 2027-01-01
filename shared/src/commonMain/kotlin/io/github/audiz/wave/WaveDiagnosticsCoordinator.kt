package io.github.audiz.wave

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.collectMusicStorageStats
import io.github.audiz.currentTimeMillis
import io.github.audiz.likes.LikedAlbumEntry
import io.github.audiz.likes.LikedArtistEntry
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.player.TrackPlayStatsStore
import io.github.audiz.readTextFile
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import io.github.audiz.wave.telemetry.WaveTelemetryModelDeltaInput
import io.github.audiz.wave.telemetry.WaveTelemetryPreview
import io.github.audiz.wave.telemetry.WaveTelemetryQueueStore
import io.github.audiz.writeTextFileAtomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class WaveDiagnosticsCoordinator(
    private val scope: CoroutineScope,
    private val getMusicStoragePath: () -> String,
    private val likedTracksStore: LikedTracksStore,
    private val trackPlayStatsStore: TrackPlayStatsStore,
    private val artistSimilarityStore: ArtistSimilarityStore,
    private val tasteModelStore: TasteModelStore,
    private val waveTelemetryQueueStore: WaveTelemetryQueueStore,
    private val remoteWaveCoordinator: RemoteWaveCoordinator,
    private val isWaveTelemetryOptIn: () -> Boolean,
    private val getArtistVectorMap: () -> ArtistVectorMap?,
    private val awaitCollectionStoreLoaded: suspend () -> Unit = {},
    private val getLikedArtistsEntries: () -> List<LikedArtistEntry> = { emptyList() },
    private val getLikedAlbumsEntries: () -> List<LikedAlbumEntry> = { emptyList() },
    private val getCollectionVersion: () -> Long = { 0L },
    private val getCollectionSignals: () -> UserCollectionTasteBundle = { UserCollectionTasteBundle.EMPTY },
    private val getHiddenArtistsVersion: () -> Long = { 0L },
    private val getHiddenArtists: () -> Set<String> = { emptySet() },
) {
    var tasteStatistics by mutableStateOf<TasteStatisticsSnapshot?>(null)
        private set
    var isTasteStatisticsLoading by mutableStateOf(false)
        private set
    var isTasteExporting by mutableStateOf(false)
        private set
    var tasteExportPath by mutableStateOf<String?>(null)
        private set
    var tasteExportMessage by mutableStateOf<String?>(null)
        private set

    fun buildTelemetryModelDelta(): WaveTelemetryModelDeltaInput? {
        val agg = tasteModelStore.snapshotAggregated()
        if (agg.totalSteps < MIN_DELTA_STEPS) return null
        return WaveTelemetryModelDeltaInput(
            weightsEpoch = agg.weightsEpoch,
            deltaWeights = agg.deltaWeights.toList(),
            deltaBias = agg.bias,
            totalSteps = agg.totalSteps,
        )
    }

    suspend fun loadWaveTelemetryPreview(): WaveTelemetryPreview = withContext(DispatcherIO) {
        if (isWaveTelemetryOptIn()) {
            waveTelemetryQueueStore.awaitLoaded()
        }
        val map = getArtistVectorMap()
        val agg = tasteModelStore.snapshotAggregated()
        val modelVer = remoteWaveCoordinator.lastServerModelVersion
            .takeIf { it > 0 }
            ?: (map?.version ?: 1)
        waveTelemetryQueueStore.buildPreview(
            basisEpoch = map?.basisEpoch ?: 1,
            weightsEpoch = agg.weightsEpoch,
            modelVer = modelVer,
            modelDelta = buildTelemetryModelDelta(),
        )
    }

    fun refreshTasteStatistics() {
        if (isTasteStatisticsLoading) return
        isTasteStatisticsLoading = true
        scope.launch {
            try {
                awaitDataStoresLoaded()
                val basePath = getMusicStoragePath().trim()
                val snapshot = withContext(DispatcherIO) {
                    val traceLines = readTraceLines(basePath)
                    val likes = likedTracksStore.allEntriesSortedNewestFirst()
                    val clustersCount = tasteModelStore.clustersFor(
                        map = getArtistVectorMap(),
                        likesVersion = likedTracksStore.currentMutationVersion,
                        getLikes = { likes },
                        hiddenVersion = getHiddenArtistsVersion(),
                        getHiddenArtists = getHiddenArtists,
                        collectionVersion = getCollectionVersion(),
                        getCollectionSignals = getCollectionSignals,
                    ).clusters.size
                    TasteStatisticsBuilder.build(
                        likes = likes,
                        trackStats = trackPlayStatsStore.exportEntries(),
                        graphEdges = artistSimilarityStore.exportEdges(),
                        traceLines = traceLines,
                        nowMs = currentTimeMillis(),
                        likedArtists = getLikedArtistsEntries(),
                        likedAlbums = getLikedAlbumsEntries(),
                    ).copy(
                        tasteClustersCount = clustersCount,
                        storageStats = collectMusicStorageStats(basePath),
                    )
                }
                tasteStatistics = snapshot
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось собрать статистику вкуса: ${e.message}")
            } finally {
                isTasteStatisticsLoading = false
            }
        }
    }

    fun exportWaveDiagnostics() {
        if (isTasteExporting) return
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) {
            tasteExportMessage = "Не задана папка хранения музыки"
            return
        }
        isTasteExporting = true
        tasteExportMessage = null
        scope.launch {
            try {
                awaitDataStoresLoaded()
                val exportPath = "${basePath.trimEnd('/', '\\')}/ourwave_profile_export.json"
                val (snapshot, bytesCount, written) = withContext(DispatcherIO) {
                    val traceLines = readTraceLines(basePath)
                    val edges = artistSimilarityStore.exportEdges()
                    val stats = trackPlayStatsStore.exportEntries()
                    val likes = likedTracksStore.allEntriesSortedNewestFirst()
                    val clustersCount = tasteModelStore.clustersFor(
                        map = getArtistVectorMap(),
                        likesVersion = likedTracksStore.currentMutationVersion,
                        getLikes = { likes },
                        hiddenVersion = getHiddenArtistsVersion(),
                        getHiddenArtists = getHiddenArtists,
                        collectionVersion = getCollectionVersion(),
                        getCollectionSignals = getCollectionSignals,
                    ).clusters.size
                    val snap = TasteStatisticsBuilder.build(
                        likes = likes,
                        trackStats = stats,
                        graphEdges = edges,
                        traceLines = traceLines,
                        nowMs = currentTimeMillis(),
                        likedArtists = getLikedArtistsEntries(),
                        likedAlbums = getLikedAlbumsEntries(),
                    ).copy(
                        tasteClustersCount = clustersCount,
                        storageStats = collectMusicStorageStats(basePath),
                    )
                    val json = TasteStatisticsBuilder.buildExportJson(
                        snapshot = snap,
                        graphEdges = edges,
                        trackStats = stats,
                        traceLines = traceLines,
                        exportedAtMs = currentTimeMillis(),
                    )
                    val ok = writeTextFileAtomic(exportPath, json)
                    Triple(snap, json.encodeToByteArray().size, ok)
                }
                tasteStatistics = snapshot
                if (written) {
                    tasteExportPath = exportPath
                    val kb = (bytesCount / 1024).coerceAtLeast(1)
                    tasteExportMessage = "Сохранено ($kb КБ): $exportPath"
                } else {
                    tasteExportMessage = "Не удалось записать файл $exportPath"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                tasteExportMessage = "Ошибка экспорта: ${e.message}"
            } finally {
                isTasteExporting = false
            }
        }
    }

    private suspend fun awaitDataStoresLoaded() {
        likedTracksStore.awaitLoaded()
        awaitCollectionStoreLoaded()
        trackPlayStatsStore.awaitLoaded()
        artistSimilarityStore.awaitLoaded()
        tasteModelStore.awaitLoaded()
    }

    private fun readTraceLines(basePath: String): List<String> {
        if (basePath.isBlank()) return emptyList()
        return readTextFile(OurWaveTraceLogger.storagePath(basePath))
            ?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toList()
            .orEmpty()
    }

    private companion object {
        const val TAG = "WaveDiagnosticsCoordinator"
        const val MIN_DELTA_STEPS = 50L
    }
}
