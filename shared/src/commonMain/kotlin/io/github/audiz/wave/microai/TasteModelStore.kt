package io.github.audiz.wave.microai

import io.github.audiz.DispatcherIO
import io.github.audiz.currentTimeMillis
import io.github.audiz.generateRandomSessionToken
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.UserCollectionTasteBundle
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val ioMutex = Mutex()
    private val loadedSignal = CompletableDeferred<Unit>()
    private val pendingSaves = Channel<Unit>(Channel.CONFLATED)

    private data class ClusterCacheKey(
        val basisEpoch: Int,
        val mapVersion: Int,
        val replicaGeneration: Long,
        val likesVersion: Long,
        val collectionVersion: Long,
        val hiddenVersion: Long,
    )

    private var localDeviceId: String = ""
    private var replicas = LinkedHashMap<String, MicroAiDeviceReplica>()
    private var pendingBeforeLoadReplica: MicroAiDeviceReplica? = null
    private var aggregatedCache: AggregatedTasteModel = MicroAiCrdt.aggregate(emptyMap())
    private var replicaGeneration: Long = 0L
    private var likesWarmStartCache: LikesWarmStartBase? = null
    private var clusterCache: TasteClusterSnapshot = TasteClusterSnapshot.EMPTY
    private var clusterCacheKey: ClusterCacheKey? = null
    private var autoplayStreak: Int = 0
    private var lastSkipEventAtMs: Long = 0L
    private var rapidSkipBurstCount: Int = 0
    private val sessionFeatureRing = ArrayDeque<SessionFeatureHistoryEntry>(MAX_SESSION_FEATURE_HISTORY)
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

    suspend fun reloadFromDisk() {
        loadIfNeeded()
    }

    fun snapshotAggregated(): AggregatedTasteModel = synchronized(lock) { aggregatedCache }

    fun localDeviceId(): String = synchronized(lock) { ensureDeviceIdLocked() }

    fun resetAutoplayStreak() = synchronized(lock) {
        autoplayStreak = 0
    }

    fun resetSessionLearningWindow() = synchronized(lock) {
        sessionFeatureRing.clear()
        rapidSkipBurstCount = 0
        lastSkipEventAtMs = 0L
    }

    fun recordOutcome(
        event: MicroAiTrainingEvent,
        repulsionRing: SessionRepulsionRing,
    ): MicroAiLearnResult {
        startWriterIfNeeded()
        var shouldSave = false
        val now = nowMs()
        val result = synchronized(lock) {
            val localRep = currentMutableLocalReplicaLocked()
            val candidateBurstCount = if (
                lastSkipEventAtMs > 0L &&
                now >= lastSkipEventAtMs &&
                now - lastSkipEventAtMs <= RAPID_SKIP_BURST_WINDOW_MS
            ) {
                rapidSkipBurstCount + 1
            } else {
                0
            }
            val recentHistory = if (sessionFeatureRing.isEmpty()) emptyList() else sessionFeatureRing.toList()
            val res = MicroAiLearner.processOutcome(
                localReplica = localRep,
                aggregated = aggregatedCache,
                event = event,
                repulsionRing = repulsionRing,
                autoplayStreakBefore = autoplayStreak,
                rapidSkipBurstCount = candidateBurstCount,
                recentSessionOutcomes = recentHistory,
            )
            autoplayStreak = res.autoplayStreakAfter
            when {
                res.target?.isSkip == true -> {
                    rapidSkipBurstCount = candidateBurstCount
                    lastSkipEventAtMs = now
                }
                res.target != null -> {
                    rapidSkipBurstCount = 0
                    lastSkipEventAtMs = 0L
                }
            }
            val feat = event.featuresBeforePlay
            val tgt = res.target
            if (feat != null && feat.size == MicroAiWeightSpec.FEATURE_COUNT && tgt != null && (tgt.isPositive || tgt.isSkip)) {
                if (sessionFeatureRing.size >= MAX_SESSION_FEATURE_HISTORY) {
                    sessionFeatureRing.removeFirst()
                }
                sessionFeatureRing.addLast(
                    SessionFeatureHistoryEntry(
                        features = feat.copyOf(),
                        isPositive = tgt.isPositive,
                        mode = event.mode,
                        phase = event.phaseAtStart,
                        isFocusedArtist = event.isFocusedArtist,
                        sampleWeight = tgt.sampleWeight,
                    )
                )
            }
            if (res.updatedReplica !== localRep) {
                commitLocalReplicaUpdateLocked(res.updatedReplica)
                shouldSave = true
            }
            res
        }
        if (shouldSave) {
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
            val localRep = currentMutableLocalReplicaLocked()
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
            commitLocalReplicaUpdateLocked(updated)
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
            val localRep = currentMutableLocalReplicaLocked()
            val updated = MicroAiCrdt.updateArtistDelta(
                localReplica = localRep,
                artistKey = artistKey,
                addPosW = weight,
                addAlpha = weight * 0.6f,
                hourBucketIndex = timeCtx.hourHistIndex,
                hourWeight = weight,
            )
            commitLocalReplicaUpdateLocked(updated)
        }
        pendingSaves.trySend(Unit)
    }

    fun recordAppWideNegativeSkip(artistKey: String, weight: Float = 0.35f) {
        if (artistKey.isBlank() || weight <= 0f) return
        startWriterIfNeeded()
        synchronized(lock) {
            val localRep = currentMutableLocalReplicaLocked()
            val updated = MicroAiCrdt.updateArtistDelta(
                localReplica = localRep,
                artistKey = artistKey,
                addNegW = weight,
                addBeta = weight * 0.85f,
            )
            commitLocalReplicaUpdateLocked(updated)
        }
        pendingSaves.trySend(Unit)
    }

    fun recordDiversityOutcome(
        familyId: Int,
        isFreshArtist: Boolean,
        isRepeatCore: Boolean,
        isPositive: Boolean,
    ) {
        if (!isFreshArtist && !isRepeatCore) return
        startWriterIfNeeded()
        synchronized(lock) {
            val localRep = currentMutableLocalReplicaLocked()
            val updated = MicroAiCrdt.updateFamilyDiversity(
                localReplica = localRep,
                familyId = familyId,
                isFreshArtist = isFreshArtist,
                isRepeatCore = isRepeatCore,
                isPositive = isPositive,
            )
            if (updated !== localRep) {
                commitLocalReplicaUpdateLocked(updated)
            }
        }
        pendingSaves.trySend(Unit)
    }

    fun clustersFor(
        map: ArtistVectorMap?,
        likesVersion: Long,
        getLikes: () -> List<LikedTrackEntry>,
        hiddenVersion: Long,
        getHiddenArtists: () -> Collection<String>,
        collectionVersion: Long = 0L,
        getCollectionSignals: () -> UserCollectionTasteBundle = { UserCollectionTasteBundle.EMPTY },
    ): TasteClusterSnapshot {
        if (map == null) return TasteClusterSnapshot.EMPTY
        val now = nowMs()
        val dayBucket = if (now > 0L) now / 86_400_000L else 0L
        val (key, cachedCluster, cachedLikesBase, agg) = synchronized(lock) {
            val k = ClusterCacheKey(
                basisEpoch = map.basisEpoch,
                mapVersion = map.version,
                replicaGeneration = replicaGeneration,
                likesVersion = likesVersion,
                collectionVersion = collectionVersion,
                hiddenVersion = hiddenVersion,
            )
            val hit = if (clusterCacheKey == k && clusterCache.basisEpoch == map.basisEpoch) clusterCache else null
            val warm = likesWarmStartCache?.takeIf {
                likesVersion >= 0L &&
                    it.basisEpoch == map.basisEpoch &&
                    it.mapVersion == map.version &&
                    it.likesVersion == likesVersion &&
                    it.collectionVersion == collectionVersion &&
                    it.dayBucket == dayBucket
            }
            Quad(k, hit, warm, aggregatedCache)
        }
        if (cachedCluster != null) return cachedCluster

        val likesBase = cachedLikesBase ?: MicroAiCrdt.buildLikesWarmStart(
            map = map,
            likes = getLikes(),
            nowMs = now,
            likesVersion = likesVersion,
            collectionSignals = getCollectionSignals(),
            collectionVersion = collectionVersion,
        )
        val rebuilt = MicroAiCrdt.rebuildClusters(
            map = map,
            aggregated = agg,
            likes = emptyList(),
            hiddenArtistNames = getHiddenArtists(),
            nowMs = now,
            precomputedLikesBase = likesBase,
        )
        synchronized(lock) {
            if (likesVersion >= 0L) {
                likesWarmStartCache = likesBase
            }
            clusterCache = rebuilt
            clusterCacheKey = key
        }
        return rebuilt
    }

    fun clustersFor(
        map: ArtistVectorMap?,
        likes: List<LikedTrackEntry>,
        hiddenArtistNames: Collection<String> = emptyList(),
        collectionSignals: UserCollectionTasteBundle = UserCollectionTasteBundle.EMPTY,
    ): TasteClusterSnapshot {
        if (map == null) return TasteClusterSnapshot.EMPTY
        val agg = snapshotAggregated()
        return MicroAiCrdt.rebuildClusters(
            map = map,
            aggregated = agg,
            likes = likes,
            hiddenArtistNames = hiddenArtistNames,
            nowMs = nowMs(),
            collectionSignals = collectionSignals,
        )
    }

    fun exportReplicas(): Map<String, MicroAiDeviceReplica> = synchronized(lock) {
        val out = LinkedHashMap(replicas)
        val pending = pendingBeforeLoadReplica
        if (pending != null && pending.seq > 0L) {
            val devId = ensureDeviceIdLocked()
            val prev = out[devId] ?: MicroAiDeviceReplica()
            out[devId] = MicroAiCrdt.mergeLocalPendingIntoLoaded(prev, pending)
        }
        out
    }

    fun mergeReplicas(incoming: Map<String, MicroAiDeviceReplica>): Int {
        if (incoming.isEmpty()) return 0
        startWriterIfNeeded()
        val changed = synchronized(lock) {
            val (merged, updatedCount) = MicroAiCrdt.mergeReplicas(replicas, incoming)
            if (updatedCount > 0) {
                replicas = LinkedHashMap(merged)
                recomputeAggregatedLocked()
                replicaGeneration++
                clusterCacheKey = null
            }
            updatedCount
        }
        if (changed > 0) {
            pendingSaves.trySend(Unit)
        }
        return changed
    }

    suspend fun flushNowForTest() {
        loadIfNeeded()
        saveNow()
    }

    fun close() {
        pendingSaves.close()
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun currentMutableLocalReplicaLocked(): MicroAiDeviceReplica {
        if (loadedFromPath == null && localDeviceId.isBlank()) {
            return pendingBeforeLoadReplica ?: MicroAiDeviceReplica()
        }
        val devId = ensureDeviceIdLocked()
        return replicas[devId] ?: MicroAiDeviceReplica()
    }

    private fun commitLocalReplicaUpdateLocked(updated: MicroAiDeviceReplica) {
        if (loadedFromPath == null && localDeviceId.isBlank()) {
            pendingBeforeLoadReplica = updated
        } else {
            val devId = ensureDeviceIdLocked()
            replicas[devId] = updated
        }
        recomputeAggregatedLocked()
        replicaGeneration++
        clusterCacheKey = null
    }

    private fun recomputeAggregatedLocked() {
        val pending = pendingBeforeLoadReplica
        aggregatedCache = if (pending != null && pending.seq > 0L) {
            val view = LinkedHashMap<String, MicroAiDeviceReplica>(replicas.size + 1)
            view.putAll(replicas)
            view[PENDING_LOCAL_KEY] = pending
            MicroAiCrdt.aggregate(view)
        } else {
            MicroAiCrdt.aggregate(replicas)
        }
    }

    private fun ensureDeviceIdLocked(): String {
        if (localDeviceId.isBlank()) {
            localDeviceId = "dev_${generateRandomSessionToken().take(12)}"
        }
        return localDeviceId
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
                loadIfNeeded()
                saveNow()
            }
        }
    }

    private suspend fun loadIfNeeded() = ioMutex.withLock {
        loadIfNeededHoldingIoMutex()
    }

    private suspend fun loadIfNeededHoldingIoMutex() {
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
        var foldedPending = false
        try {
            val raw = withContext(DispatcherIO) { readStorage(filePath) }
            if (!raw.isNullOrBlank()) {
                val parsed = json.decodeFromString(MicroAiTasteModelFile.serializer(), raw)
                val shouldResetWeights = parsed.weightsEpoch < MicroAiCrdt.CURRENT_WEIGHTS_EPOCH
                val normalizedIncoming = if (shouldResetWeights) {
                    parsed.replicas.mapValues { (_, rep) ->
                        val cleanedArtists = if (parsed.weightsEpoch < 4) {
                            rep.artistDeltas.mapValues { (_, d) ->
                                if (d.posW > MicroAiCrdt.LEGACY_DUPLICATE_STORM_POS_THRESHOLD) {
                                    d.copy(
                                        posW = minOf(d.posW, MicroAiCrdt.MAX_SINGLE_ARTIST_POS_W),
                                        alpha = minOf(d.alpha, MicroAiCrdt.MAX_SINGLE_ARTIST_POS_W),
                                    )
                                } else {
                                    d
                                }
                            }
                        } else {
                            rep.artistDeltas
                        }
                        rep.copy(
                            deltaBias = 0f,
                            deltaWeights = List(MicroAiWeightSpec.FEATURE_COUNT) { 0f },
                            artistDeltas = cleanedArtists,
                        )
                    }
                } else {
                    parsed.replicas
                }
                synchronized(lock) {
                    if (localDeviceId.isBlank() && parsed.localDeviceId.isNotBlank()) {
                        localDeviceId = parsed.localDeviceId
                    }
                    val devId = ensureDeviceIdLocked()
                    val (mergedMap, _) = MicroAiCrdt.mergeReplicas(replicas, normalizedIncoming)
                    val nextReplicas = LinkedHashMap(mergedMap)
                    val pending = pendingBeforeLoadReplica
                    if (pending != null && pending.seq > 0L) {
                        val base = nextReplicas[devId] ?: MicroAiDeviceReplica()
                        nextReplicas[devId] = MicroAiCrdt.mergeLocalPendingIntoLoaded(base, pending)
                        pendingBeforeLoadReplica = null
                        foldedPending = true
                    }
                    if (shouldResetWeights) {
                        foldedPending = true
                    }
                    replicas = nextReplicas
                    recomputeAggregatedLocked()
                    replicaGeneration++
                    clusterCacheKey = null
                    loadedFromPath = filePath
                }
            } else {
                synchronized(lock) {
                    val devId = ensureDeviceIdLocked()
                    val pending = pendingBeforeLoadReplica
                    if (pending != null && pending.seq > 0L) {
                        val base = replicas[devId] ?: MicroAiDeviceReplica()
                        replicas[devId] = MicroAiCrdt.mergeLocalPendingIntoLoaded(base, pending)
                        pendingBeforeLoadReplica = null
                        foldedPending = true
                    }
                    recomputeAggregatedLocked()
                    loadedFromPath = filePath
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось загрузить $filePath: ${e.message}")
            synchronized(lock) {
                val devId = ensureDeviceIdLocked()
                val pending = pendingBeforeLoadReplica
                if (pending != null && pending.seq > 0L) {
                    val base = replicas[devId] ?: MicroAiDeviceReplica()
                    replicas[devId] = MicroAiCrdt.mergeLocalPendingIntoLoaded(base, pending)
                    pendingBeforeLoadReplica = null
                    foldedPending = true
                }
                recomputeAggregatedLocked()
                loadedFromPath = filePath
            }
        } finally {
            loadedSignal.complete(Unit)
        }
        if (foldedPending) {
            pendingSaves.trySend(Unit)
        }
    }

    private suspend fun saveNow() = ioMutex.withLock {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return@withLock
        // Always ensure existing file on this path is loaded & folded before overwriting it.
        loadIfNeededHoldingIoMutex()
        val filePath = modelFilePath(basePath)
        val payload = synchronized(lock) {
            if (loadedFromPath != filePath) return@synchronized null
            MicroAiTasteModelFile(
                version = 1,
                weightsEpoch = MicroAiCrdt.CURRENT_WEIGHTS_EPOCH,
                localDeviceId = ensureDeviceIdLocked(),
                replicas = LinkedHashMap(replicas),
            )
        } ?: return@withLock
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
        private const val RAPID_SKIP_BURST_WINDOW_MS = 15_000L
        private const val MAX_SESSION_FEATURE_HISTORY = 8
        private const val PENDING_LOCAL_KEY = "__pending_local__"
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
