package io.github.audiz.wave.microai

import io.github.audiz.DispatcherIO
import io.github.audiz.currentTimeMillis
import io.github.audiz.generateRandomSessionToken
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.localTimezoneOffsetMs
import io.github.audiz.readTextFile
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import io.github.audiz.writeTextFileAtomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

internal class TasteModelStore(
    private val scope: CoroutineScope,
    private val getMusicStoragePath: () -> String,
    private val readStorage: (String) -> String? = ::readTextFile,
    private val writeStorage: (String, String) -> Boolean = ::writeTextFileAtomic,
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val tzOffsetMs: () -> Long = ::localTimezoneOffsetMs,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
) {
    private val lock = Any()
    private val loadedSignal = CompletableDeferred<Unit>()
    private val pendingSaves = Channel<Unit>(Channel.CONFLATED)

    private var localDeviceId: String = ""
    private var replicas = LinkedHashMap<String, MicroAiDeviceReplica>()
    private var aggregatedCache: AggregatedTasteModel = MicroAiCrdt.aggregate(emptyMap())
    private var clusterCache: TasteClusterSnapshot = TasteClusterSnapshot.EMPTY
    private var clusterCacheKey: Long = -1L
    private var autoplayStreak: Int = 0
    private var loadedFromPath: String? = null
    private var writerStarted = false

    fun preload() {
        startWriterIfNeeded()
        scope.launch(DispatcherIO) {
            loadIfNeeded()
        }
    }

    suspend fun awaitLoaded() {
        loadIfNeeded()
        loadedSignal.await()
    }

    fun snapshotAggregated(): AggregatedTasteModel = synchronized(lock) { aggregatedCache }

    fun localDeviceId(): String = synchronized(lock) { ensureDeviceIdLocked() }

    fun resetAutoplayStreak() = synchronized(lock) {
        autoplayStreak = 0
    }

    fun recordOutcome(
        event: MicroAiTrainingEvent,
        repulsionRing: SessionRepulsionRing,
    ): MicroAiLearnResult {
        startWriterIfNeeded()
        val result = synchronized(lock) {
            val devId = ensureDeviceIdLocked()
            val localRep = replicas[devId] ?: MicroAiDeviceReplica()
            val res = MicroAiLearner.processOutcome(
                localReplica = localRep,
                aggregated = aggregatedCache,
                event = event,
                repulsionRing = repulsionRing,
                autoplayStreakBefore = autoplayStreak,
            )
            autoplayStreak = res.autoplayStreakAfter
            if (res.updatedReplica !== localRep) {
                replicas[devId] = res.updatedReplica
                aggregatedCache = MicroAiCrdt.aggregate(replicas)
                clusterCacheKey = -1L
            }
            res
        }
        if (result.updatedReplica.seq > 0L) {
            pendingSaves.trySend(Unit)
        }
        return result
    }

    fun recordExplicitArtistPreference(
        artistKey: String,
        positive: Boolean,
        weight: Float = 1.0f,
    ) {
        if (artistKey.isBlank()) return
        startWriterIfNeeded()
        val timeCtx = LocalTimeContext.fromEpochMs(nowMs(), tzOffsetMs())
        synchronized(lock) {
            val devId = ensureDeviceIdLocked()
            val localRep = replicas[devId] ?: MicroAiDeviceReplica()
            val updated = if (positive) {
                MicroAiCrdt.updateArtistDelta(
                    localReplica = localRep,
                    artistKey = artistKey,
                    addPosW = weight,
                    addAlpha = weight,
                    hourBucketIndex = timeCtx.hourHistIndex,
                    hourWeight = weight,
                )
            } else {
                MicroAiCrdt.updateArtistDelta(
                    localReplica = localRep,
                    artistKey = artistKey,
                    addNegW = weight,
                    addBeta = weight,
                )
            }
            replicas[devId] = updated
            aggregatedCache = MicroAiCrdt.aggregate(replicas)
            clusterCacheKey = -1L
            autoplayStreak = 0
        }
        pendingSaves.trySend(Unit)
    }

    /** Updates sparse M1..M8 artist taste & hour_hist from non-Wave listening without training Wave linear weights. */
    fun recordAppWidePositiveListen(artistKey: String, weight: Float = 0.5f) {
        if (artistKey.isBlank() || weight <= 0f) return
        startWriterIfNeeded()
        val timeCtx = LocalTimeContext.fromEpochMs(nowMs(), tzOffsetMs())
        synchronized(lock) {
            val devId = ensureDeviceIdLocked()
            val localRep = replicas[devId] ?: MicroAiDeviceReplica()
            val updated = MicroAiCrdt.updateArtistDelta(
                localReplica = localRep,
                artistKey = artistKey,
                addPosW = weight,
                addAlpha = weight * 0.6f,
                hourBucketIndex = timeCtx.hourHistIndex,
                hourWeight = weight,
            )
            replicas[devId] = updated
            aggregatedCache = MicroAiCrdt.aggregate(replicas)
            clusterCacheKey = -1L
        }
        pendingSaves.trySend(Unit)
    }

    fun clustersFor(
        map: ArtistVectorMap?,
        likes: List<LikedTrackEntry>,
        hiddenArtistNames: Collection<String> = emptyList(),
    ): TasteClusterSnapshot {
        if (map == null) return TasteClusterSnapshot.EMPTY
        val key = computeClusterCacheKey(map.basisEpoch, map.version, likes.size, hiddenArtistNames.size)
        synchronized(lock) {
            if (clusterCacheKey == key && clusterCache.basisEpoch == map.basisEpoch) {
                return clusterCache
            }
        }
        val agg = snapshotAggregated()
        val rebuilt = MicroAiCrdt.rebuildClusters(
            map = map,
            aggregated = agg,
            likes = likes,
            hiddenArtistNames = hiddenArtistNames,
            nowMs = nowMs(),
        )
        synchronized(lock) {
            clusterCache = rebuilt
            clusterCacheKey = key
        }
        return rebuilt
    }

    fun exportReplicas(): Map<String, MicroAiDeviceReplica> = synchronized(lock) {
        LinkedHashMap(replicas)
    }

    fun mergeReplicas(incoming: Map<String, MicroAiDeviceReplica>): Int {
        if (incoming.isEmpty()) return 0
        startWriterIfNeeded()
        val changed = synchronized(lock) {
            val (merged, updatedCount) = MicroAiCrdt.mergeReplicas(replicas, incoming)
            if (updatedCount > 0) {
                replicas = LinkedHashMap(merged)
                aggregatedCache = MicroAiCrdt.aggregate(replicas)
                clusterCacheKey = -1L
            }
            updatedCount
        }
        if (changed > 0) {
            pendingSaves.trySend(Unit)
        }
        return changed
    }

    suspend fun flushNowForTest() {
        saveNow()
    }

    fun close() {
        pendingSaves.close()
    }

    private fun ensureDeviceIdLocked(): String {
        if (localDeviceId.isBlank()) {
            localDeviceId = "dev_${generateRandomSessionToken().take(12)}"
        }
        return localDeviceId
    }

    private fun computeClusterCacheKey(epoch: Int, version: Int, likesCount: Int, hiddenCount: Int): Long {
        val agg = synchronized(lock) { aggregatedCache }
        return (epoch.toLong() shl 40) xor
            (version.toLong() shl 32) xor
            (agg.totalPlays shl 16) xor
            (likesCount.toLong() shl 8) xor
            hiddenCount.toLong()
    }

    private fun startWriterIfNeeded() {
        synchronized(lock) {
            if (writerStarted) return
            writerStarted = true
        }
        scope.launch(DispatcherIO) {
            loadIfNeeded()
            for (signal in pendingSaves) {
                if (debounceMs > 0L) delay(debounceMs)
                saveNow()
            }
        }
    }

    private suspend fun loadIfNeeded() {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) {
            loadedSignal.complete(Unit)
            return
        }
        val filePath = modelFilePath(basePath)
        synchronized(lock) {
            if (loadedFromPath == filePath) {
                loadedSignal.complete(Unit)
                return
            }
        }
        try {
            val raw = withContext(DispatcherIO) { readStorage(filePath) }
            if (!raw.isNullOrBlank()) {
                val parsed = json.decodeFromString(MicroAiTasteModelFile.serializer(), raw)
                synchronized(lock) {
                    if (localDeviceId.isBlank() && parsed.localDeviceId.isNotBlank()) {
                        localDeviceId = parsed.localDeviceId
                    }
                    val (merged, _) = MicroAiCrdt.mergeReplicas(replicas, parsed.replicas)
                    replicas = LinkedHashMap(merged)
                    aggregatedCache = MicroAiCrdt.aggregate(replicas)
                    clusterCacheKey = -1L
                    loadedFromPath = filePath
                }
            } else {
                synchronized(lock) {
                    ensureDeviceIdLocked()
                    loadedFromPath = filePath
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось загрузить $filePath: ${e.message}")
            synchronized(lock) {
                ensureDeviceIdLocked()
                loadedFromPath = filePath
            }
        } finally {
            loadedSignal.complete(Unit)
        }
    }

    private suspend fun saveNow() {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return
        val filePath = modelFilePath(basePath)
        val payload = synchronized(lock) {
            MicroAiTasteModelFile(
                version = 1,
                localDeviceId = ensureDeviceIdLocked(),
                replicas = LinkedHashMap(replicas),
            )
        }
        try {
            val encoded = json.encodeToString(MicroAiTasteModelFile.serializer(), payload)
            withContext(DispatcherIO) { writeStorage(filePath, encoded) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось сохранить $filePath: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "TasteModelStore"
        private const val DEFAULT_DEBOUNCE_MS = 2_500L
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        internal fun modelFilePath(musicStoragePath: String): String {
            val trimmed = musicStoragePath.trimEnd('/', '\\')
            return "$trimmed/playlists/taste_model.json"
        }
    }
}
